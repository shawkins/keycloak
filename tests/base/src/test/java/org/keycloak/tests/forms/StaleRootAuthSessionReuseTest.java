/*
 * Copyright 2026 Red Hat, Inc. and/or its affiliates
 * and other contributors as indicated by the @author tags.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.keycloak.tests.forms;

import java.nio.charset.StandardCharsets;

import org.keycloak.common.util.Base64Url;
import org.keycloak.cookie.CookieType;
import org.keycloak.models.RealmModel;
import org.keycloak.testframework.annotations.InjectRealm;
import org.keycloak.testframework.annotations.InjectUser;
import org.keycloak.testframework.annotations.KeycloakIntegrationTest;
import org.keycloak.testframework.injection.LifeCycle;
import org.keycloak.testframework.oauth.OAuthClient;
import org.keycloak.testframework.oauth.annotations.InjectOAuthClient;
import org.keycloak.testframework.realm.ManagedRealm;
import org.keycloak.testframework.realm.ManagedUser;
import org.keycloak.testframework.realm.UserBuilder;
import org.keycloak.testframework.realm.UserConfig;
import org.keycloak.testframework.remote.runonserver.InjectRunOnServer;
import org.keycloak.testframework.remote.runonserver.RunOnServerClient;
import org.keycloak.testframework.ui.annotations.InjectWebDriver;
import org.keycloak.testframework.ui.webdriver.ManagedWebDriver;
import org.keycloak.testsuite.util.oauth.AccessTokenResponse;
import org.keycloak.testsuite.util.oauth.AuthorizationEndpointResponse;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.openqa.selenium.By;
import org.openqa.selenium.Cookie;
import org.openqa.selenium.WindowType;

/**
 * A root authentication session that has the ID of a user session can outlive that session (for example when an
 * admin logs out all sessions, or when the user is deleted) if a tab is left uncompleted in it. The browser still
 * holds the AUTH_SESSION_ID cookie of that root, so a different user logging in through the same browser would get the
 * ID of the removed session. The tabs of such a root remember the user of the session. The authorization endpoint does
 * not join such a root, and a login of a different user submitted in it is rejected, the root is removed and the
 * cookie is expired.
 */
@KeycloakIntegrationTest
public class StaleRootAuthSessionReuseTest {

    private static final String LOGIN_TIMEOUT = "Login timeout";

    @InjectRealm
    ManagedRealm realm;

    @InjectOAuthClient(lifecycle = LifeCycle.METHOD)
    OAuthClient oauth;

    @InjectWebDriver(lifecycle = LifeCycle.METHOD)
    ManagedWebDriver driver;

    @InjectRunOnServer(permittedPackages = {"org.keycloak.tests"})
    RunOnServerClient runOnServer;

    @InjectUser(ref = "user-a", config = UserAConfig.class, lifecycle = LifeCycle.METHOD)
    ManagedUser userA;

    @InjectUser(ref = "user-b", config = UserBConfig.class, lifecycle = LifeCycle.METHOD)
    ManagedUser userB;

    public static class UserAConfig implements UserConfig {
        @Override
        public UserBuilder configure(UserBuilder user) {
            return user.username("stale-root-user-a").name("Stale", "UserA").email("stale-root-user-a@localhost")
                    .emailVerified(true).password("password-a");
        }
    }

    public static class UserBConfig implements UserConfig {
        @Override
        public UserBuilder configure(UserBuilder user) {
            return user.username("stale-root-user-b").name("Stale", "UserB").email("stale-root-user-b@localhost")
                    .emailVerified(true).password("password-b");
        }
    }

    @Test
    void differentUserGetsFreshSessionAfterLogoutAll() {
        final String oldSid = loginAndLeaveUncompletedTab();

        realm.admin().logoutAll();
        Assertions.assertTrue(rootExists(oldSid), "Precondition: the leftover root must survive logout-all");

        assertFreshSessionAfterRemoval(oldSid, userB);
    }

    @Test
    void differentUserGetsFreshSessionAfterUserDeletion() {
        final String oldSid = loginAndLeaveUncompletedTab();

        userA.admin().remove();
        Assertions.assertFalse(rootExists(oldSid), "The leftover root must be removed on user deletion");

        assertFreshSessionAfterRemoval(oldSid, userB);
    }

    @Test
    void sameUserIsNotRejectedAfterLogoutAll() {
        loginAndLeaveUncompletedTab();

        realm.admin().logoutAll();

        AuthorizationEndpointResponse login = oauth.doLogin(userA.getUsername(), userA.getPassword());
        Assertions.assertTrue(login.isSuccess(), "The same user must be able to log in again");
    }

    @Test
    void completingTheLeftoverTabWhileSessionIsAliveIsNotRejected() {
        loginAndLeaveUncompletedTab();

        // the user session is alive, so the re-authentication form only asks for the password
        driver.driver().findElement(By.id("password")).sendKeys(userA.getPassword());
        driver.driver().findElement(By.id("kc-login")).click();
        AuthorizationEndpointResponse login = oauth.parseLoginResponse();
        Assertions.assertTrue(login.isSuccess(), "Completing the re-authentication of the same user must succeed");
    }

    /**
     * A login form opened before the first login completed is a second tab in the root that becomes the user
     * session. It has no stamp when it is created, so the stamp has to be added when the login completes.
     */
    @Test
    void tabOpenedBeforeFirstLoginCompletedIsBoundToTheUser() {
        oauth.openLoginForm();
        final String firstTabUrl = driver.driver().getCurrentUrl();
        oauth.openLoginForm();
        final String loginRootId = authSessionIdFromCookie();

        driver.driver().get(firstTabUrl);
        oauth.fillLoginForm(userA.getUsername(), userA.getPassword());
        AuthorizationEndpointResponse login = oauth.parseLoginResponse();
        Assertions.assertTrue(login.isSuccess(), "Login must succeed");
        AccessTokenResponse tokens = oauth.doAccessTokenRequest(login.getCode());
        Assertions.assertEquals(loginRootId, oauth.verifyIDToken(tokens.getIdToken()).getSessionId(),
                "Precondition: the user session takes the ID of the login root");
        Assertions.assertTrue(rootExists(loginRootId), "Precondition: the second tab keeps the root alive");

        realm.admin().logoutAll();

        assertFreshSessionAfterRemoval(loginRootId, userB);
    }

    /**
     * A new login in the same browser must not join the leftover root, so the session of the different user gets a
     * new ID. This is the first line of defence, in the authorization endpoint.
     */
    private void assertFreshSessionAfterRemoval(String oldSid, ManagedUser victim) {
        oauth.openLoginForm();
        Assertions.assertNotEquals(oldSid, authSessionIdFromCookie(),
                "The authorization endpoint must not join the leftover root");

        AuthorizationEndpointResponse login = oauth.doLogin(victim.getUsername(), victim.getPassword());
        Assertions.assertTrue(login.isSuccess(), "The login must succeed");
        AccessTokenResponse tokens = oauth.doAccessTokenRequest(login.getCode());
        Assertions.assertNotEquals(oldSid, oauth.verifyIDToken(tokens.getIdToken()).getSessionId(),
                "The new session must not reuse the ID of the removed session");
    }

    /**
     * The login form of the second tab is opened before the first login completed and submitted by a different user
     * after the session was removed. The authorization endpoint does not get a chance to refuse the root, so the
     * login is rejected in {@code attachSession}.
     */
    @Test
    void formOpenedBeforeRemovalIsRejectedWhenSubmittedAfterwards() {
        oauth.openLoginForm();
        final String firstWindow = driver.driver().getWindowHandle();
        driver.driver().switchTo().newWindow(WindowType.TAB);
        final String secondWindow = driver.driver().getWindowHandle();
        oauth.openLoginForm();
        final String loginRootId = authSessionIdFromCookie();

        driver.driver().switchTo().window(firstWindow);
        oauth.fillLoginForm(userA.getUsername(), userA.getPassword());
        Assertions.assertTrue(oauth.parseLoginResponse().isSuccess(), "Login must succeed");

        realm.admin().logoutAll();
        Assertions.assertTrue(rootExists(loginRootId), "Precondition: the second tab keeps the root alive");

        driver.driver().switchTo().window(secondWindow);
        oauth.fillLoginForm(userB.getUsername(), userB.getPassword());

        Assertions.assertTrue(driver.driver().getPageSource().contains(LOGIN_TIMEOUT),
                "The login in the leftover root must be rejected with the login timeout page");
        Assertions.assertNull(driver.driver().manage().getCookieNamed(CookieType.AUTH_SESSION_ID.getName()),
                "The AUTH_SESSION_ID cookie of the leftover root must be expired");
        Assertions.assertFalse(rootExists(loginRootId), "The leftover root must be removed");
        Assertions.assertTrue(userB.admin().getUserSessions().isEmpty(), "No session must be created for the rejected login");
    }

    /**
     * Logs in as user A, then opens a new login form with prompt=login (SSO revisit) and leaves it uncompleted. That
     * creates a root authentication session with the ID of the user session.
     */
    private String loginAndLeaveUncompletedTab() {
        AuthorizationEndpointResponse login = oauth.doLogin(userA.getUsername(), userA.getPassword());
        Assertions.assertTrue(login.isSuccess(), "Login must succeed");
        AccessTokenResponse tokens = oauth.doAccessTokenRequest(login.getCode());
        Assertions.assertTrue(tokens.isSuccess(), "Token exchange must succeed");
        final String sid = oauth.verifyIDToken(tokens.getIdToken()).getSessionId();

        oauth.loginForm().prompt("login").open();
        Assertions.assertEquals(sid, authSessionIdFromCookie());
        return sid;
    }

    private String authSessionIdFromCookie() {
        Cookie cookie = driver.driver().manage().getCookieNamed(CookieType.AUTH_SESSION_ID.getName());
        Assertions.assertNotNull(cookie, "AUTH_SESSION_ID cookie must be present");
        String encoded = cookie.getValue();
        int routeSeparator = encoded.indexOf('.');
        if (routeSeparator != -1) {
            encoded = encoded.substring(0, routeSeparator);
        }
        String signed = new String(Base64Url.decode(encoded), StandardCharsets.UTF_8);
        return signed.substring(0, signed.lastIndexOf('.'));
    }

    private boolean rootExists(String id) {
        final String realmName = realm.getName();
        return runOnServer.fetch(session -> {
            RealmModel realmModel = session.realms().getRealmByName(realmName);
            return session.authenticationSessions().getRootAuthenticationSession(realmModel, id) != null;
        }, Boolean.class);
    }
}
