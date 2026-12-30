package org.keycloak.tests.providers.client.policies;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.keycloak.Config;
import org.keycloak.models.KeycloakSession;
import org.keycloak.models.KeycloakSessionFactory;
import org.keycloak.provider.ProviderConfigProperty;
import org.keycloak.representations.idm.ClientPolicyExecutorConfigurationRepresentation;
import org.keycloak.representations.idm.ClientRepresentation;
import org.keycloak.representations.idm.ProtocolMapperRepresentation;
import org.keycloak.services.clientpolicy.ClientPolicyContext;
import org.keycloak.services.clientpolicy.context.AdminClientRegisterContext;
import org.keycloak.services.clientpolicy.context.AdminClientUpdateContext;
import org.keycloak.services.clientpolicy.executor.ClientPolicyExecutorProvider;
import org.keycloak.services.clientpolicy.executor.ClientPolicyExecutorProviderFactory;

/**
 * Test-only client policy executor that mutates {@link ClientRepresentation} fields, collections,
 * maps, and null values on admin client create/update events.
 */
public class CustomClientRepresentationMutatingExecutor implements
        ClientPolicyExecutorProviderFactory,
        ClientPolicyExecutorProvider<CustomClientRepresentationMutatingExecutor.Configuration> {

    public static final String PROVIDER_ID = "custom-client-rep-mutating-executor";
    public static final String MODE_MUTATE_FIELDS = "mutate-fields";
    public static final String MODE_NULL_OMISSION = "null-omission";
    public static final String MODE_MUTATE_DEFAULT_SCOPES_ONLY = "mutate-default-scopes-only";

    private final KeycloakSession session;
    private Configuration configuration;

    public CustomClientRepresentationMutatingExecutor() {
        this.session = null;
    }

    private CustomClientRepresentationMutatingExecutor(KeycloakSession session) {
        this.session = session;
    }

    @Override
    public ClientPolicyExecutorProvider<Configuration> create(KeycloakSession session) {
        return new CustomClientRepresentationMutatingExecutor(session);
    }

    @Override
    public String getId() {
        return PROVIDER_ID;
    }

    @Override
    public String getProviderId() {
        return PROVIDER_ID;
    }

    @Override
    public String getHelpText() {
        return "Test executor that mutates ClientRepresentation fields on admin create/update events.";
    }

    @Override
    public List<ProviderConfigProperty> getConfigProperties() {
        return List.of();
    }

    @Override
    public void init(Config.Scope config) {
    }

    @Override
    public void postInit(KeycloakSessionFactory factory) {
    }

    @Override
    public void close() {
    }

    @Override
    public Class<Configuration> getExecutorConfigurationClass() {
        return Configuration.class;
    }

    @Override
    public void setupConfiguration(Configuration config) {
        this.configuration = config;
    }

    @Override
    public void executeOnEvent(ClientPolicyContext context) {
        if (configuration == null) {
            return;
        }
        ClientRepresentation rep;
        if (context instanceof AdminClientRegisterContext registerContext) {
            rep = registerContext.getProposedClientRepresentation();
        } else if (context instanceof AdminClientUpdateContext updateContext) {
            rep = updateContext.getProposedClientRepresentation();
        } else {
            return;
        }
        if (rep == null) {
            return;
        }

        if (MODE_MUTATE_FIELDS.equals(configuration.getMode())) {
            rep.setName("Policy Name");
            rep.setRootUrl("https://policy.example.org");
            rep.setAdminUrl("https://policy.example.org/admin");
            rep.setBaseUrl("https://policy.example.org/base");
            rep.setAlwaysDisplayInConsole(true);
            rep.setNotBefore(12345);
            rep.setNodeReRegistrationTimeout(60);
            rep.setServiceAccountsEnabled(true);
            rep.setWebOrigins(new ArrayList<>(List.of("https://origin.example.org", "")));
            rep.setDefaultClientScopes(new ArrayList<>(List.of("email")));
            rep.setOptionalClientScopes(new ArrayList<>(List.of("address")));

            ProtocolMapperRepresentation mapper = new ProtocolMapperRepresentation();
            mapper.setName("policy-hardcoded-claim");
            mapper.setProtocol("openid-connect");
            mapper.setProtocolMapper("oidc-hardcoded-claim-mapper");
            mapper.setConfig(Map.of(
                    "claim.name", "policy_claim",
                    "claim.value", "policy_value",
                    "jsonType.label", "String",
                    "access.token.claim", "true"
            ));
            List<ProtocolMapperRepresentation> mappers = rep.getProtocolMappers() == null
                    ? new ArrayList<>()
                    : new ArrayList<>(rep.getProtocolMappers());
            mappers.add(mapper);
            rep.setProtocolMappers(mappers);

            Map<String, String> flowOverrides = new HashMap<>();
            flowOverrides.put("browser", session.getContext().getRealm().getBrowserFlow().getId());
            rep.setAuthenticationFlowBindingOverrides(flowOverrides);

            rep.setRegisteredNodes(Map.of("[node1.example.org]", 1000));

            Map<String, String> attributes = rep.getAttributes() == null
                    ? new HashMap<>()
                    : new HashMap<>(rep.getAttributes());
            attributes.put("custom.policy.attr", "custom-value");
            rep.setAttributes(attributes);
        } else if (MODE_NULL_OMISSION.equals(configuration.getMode())) {
            // Setting a field or attribute to null indicates omitting an override, not resetting it
            rep.setDescription(null);

            Map<String, String> attributes = rep.getAttributes() == null
                    ? new HashMap<>()
                    : new HashMap<>(rep.getAttributes());
            attributes.put("keep.attr", null);
            rep.setAttributes(attributes);

            // Setting an authenticationFlowBindingOverrides entry to null removes the override
            Map<String, String> flowOverrides = new HashMap<>();
            flowOverrides.put("direct_grant", null);
            rep.setAuthenticationFlowBindingOverrides(flowOverrides);
        } else if (MODE_MUTATE_DEFAULT_SCOPES_ONLY.equals(configuration.getMode())) {
            rep.setDefaultClientScopes(new ArrayList<>(List.of("email")));
        }
    }

    public static class Configuration extends ClientPolicyExecutorConfigurationRepresentation {
        private String mode;

        public String getMode() {
            return mode;
        }

        public void setMode(String mode) {
            this.mode = mode;
        }
    }
}
