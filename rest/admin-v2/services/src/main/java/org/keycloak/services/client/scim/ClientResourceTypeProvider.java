package org.keycloak.services.client.scim;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Predicate;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import jakarta.persistence.EntityManager;
import jakarta.persistence.criteria.CriteriaBuilder;
import jakarta.persistence.criteria.CriteriaQuery;
import jakarta.persistence.criteria.Expression;
import jakarta.persistence.criteria.Root;
import jakarta.persistence.criteria.Subquery;
import jakarta.validation.groups.Default;

import org.keycloak.authorization.fgap.AdminPermissionsSchema;
import org.keycloak.client.clienttype.ClientTypeException;
import org.keycloak.connections.jpa.JpaConnectionProvider;
import org.keycloak.connections.jpa.support.EntityManagers;
import org.keycloak.events.admin.OperationType;
import org.keycloak.events.admin.ResourceType;
import org.keycloak.events.admin.v2.AdminEventV2Builder;
import org.keycloak.models.ClientModel;
import org.keycloak.models.ClientSecretConstants;
import org.keycloak.models.Constants;
import org.keycloak.models.KeycloakSession;
import org.keycloak.models.RealmModel;
import org.keycloak.models.RoleModel;
import org.keycloak.models.UserModel;
import org.keycloak.models.jpa.entities.ClientEntity;
import org.keycloak.models.jpa.entities.RoleEntity;
import org.keycloak.models.utils.KeycloakModelUtils;
import org.keycloak.models.utils.ModelToRepresentation;
import org.keycloak.models.utils.RepresentationToModel;
import org.keycloak.models.utils.StripSecretsUtilsV2;
import org.keycloak.protocol.LoginProtocol;
import org.keycloak.protocol.LoginProtocolFactory;
import org.keycloak.protocol.oidc.OIDCClientSecretConfigWrapper;
import org.keycloak.representations.admin.v2.BaseClientRepresentation;
import org.keycloak.representations.admin.v2.OIDCClientRepresentation;
import org.keycloak.representations.admin.v2.SAMLClientRepresentation;
import org.keycloak.representations.admin.v2.validation.CreateClient;
import org.keycloak.representations.admin.v2.validation.PatchClient;
import org.keycloak.representations.admin.v2.validation.PutClient;
import org.keycloak.representations.idm.ClientRepresentation;
import org.keycloak.scim.filter.ScimFilterException;
import org.keycloak.scim.model.filter.ScimAttributeJpaExpressionResolver;
import org.keycloak.scim.model.filter.ScimJPAPredicateEvaluator;
import org.keycloak.scim.protocol.ForbiddenException;
import org.keycloak.scim.resource.schema.attribute.Attribute;
import org.keycloak.scim.resource.spi.BaseResourceTypeProvider;
import org.keycloak.scim.resource.spi.SearchOptions;
import org.keycloak.scim.resource.spi.SortField;
import org.keycloak.services.client.ClientSortField;
import org.keycloak.services.client.SimpleClientModel;
import org.keycloak.services.client.query.ClientQueryException;
import org.keycloak.services.client.query.QueryParseUtils;
import org.keycloak.services.clientpolicy.ClientPolicyException;
import org.keycloak.services.clientpolicy.context.AdminClientRegisterContext;
import org.keycloak.services.clientpolicy.context.AdminClientRegisteredContext;
import org.keycloak.services.clientpolicy.context.AdminClientUnregisterContext;
import org.keycloak.services.clientpolicy.context.AdminClientUpdateContext;
import org.keycloak.services.clientpolicy.context.AdminClientUpdatedContext;
import org.keycloak.services.clientpolicy.context.ClientModelContext;
import org.keycloak.services.clientpolicy.context.ClientSecretRotationContext;
import org.keycloak.services.error.ProblemDetail;
import org.keycloak.services.error.ProblemException;
import org.keycloak.services.error.ProblemType;
import org.keycloak.services.managers.ClientManager;
import org.keycloak.services.managers.RealmManager;
import org.keycloak.services.resources.admin.AdminEventBuilder;
import org.keycloak.services.resources.admin.AdminRoot;
import org.keycloak.services.resources.admin.fgap.AdminPermissionEvaluator;
import org.keycloak.services.resources.admin.fgap.AdminPermissions;
import org.keycloak.services.roles.RoleService;
import org.keycloak.util.JsonSerialization;
import org.keycloak.validation.ValidationUtil;
import org.keycloak.validation.jakarta.HibernateValidatorProvider;
import org.keycloak.validation.jakarta.JakartaValidatorProvider;
import org.keycloak.validation.jakarta.ValidationContext;

import static org.keycloak.models.jpa.PaginationUtils.paginateQuery;
import static org.keycloak.representations.admin.v2.validators.ClientSecretNotBlankValidator.isClientSecret;
import static org.keycloak.utils.StreamsUtil.closing;
import static org.keycloak.utils.StringUtil.isBlank;

/*
 * TODO: the static methods rely upon static schema definitions, which is something we may eventually want to make stateful 
 */
public class ClientResourceTypeProvider extends BaseResourceTypeProvider<ClientModel, BaseClientRepresentation> implements ScimAttributeJpaExpressionResolver {

    public final static Map<String, BaseClientModelSchema<? extends BaseClientRepresentation>> SCHEMAS = Map.of(
            OIDCClientRepresentation.PROTOCOL, OIDCClientModelSchema.INSTANCE,
            SAMLClientRepresentation.PROTOCOL, SAMLClientModelSchema.INSTANCE);

    /**
     * Used to read clients that have no supported protocol, such as the built-in realm clients.
     * Only the common fields are available, and clients cannot be created or updated with it.
     */
    private static final BaseClientModelSchema<BaseClientRepresentation> BASE_SCHEMA = new BaseClientModelSchema<>() {
        @Override
        public BaseClientRepresentation createRepresentation() {
            return new BaseClientRepresentation();
        }
    };
    
    private final AdminPermissionEvaluator permissions;
    private final AdminEventBuilder adminEventBuilder;
    private final RealmModel realm;
    private final JakartaValidatorProvider validator;
    private final RoleService roleService;
    
    public ClientResourceTypeProvider(KeycloakSession session) {
        super(session, SCHEMAS.values().stream());
        this.realm = session.getContext().getRealm();
        var authInfo = AdminRoot.getRealmAdminAuth(session).orElseThrow(() -> new IllegalStateException("Expected the admin to already be authenticated"));
        this.permissions = AdminPermissions.evaluator(session, realm, authInfo);
        this.adminEventBuilder = new AdminEventV2Builder(realm, permissions.adminAuth(), session, session.getContext().getConnection()).resource(ResourceType.CLIENT);
        this.validator = new HibernateValidatorProvider(new ValidationContext(session, realm));
        this.roleService = new RoleService(session, realm, permissions);
    }

    public Map<String, BaseClientModelSchema<? extends BaseClientRepresentation>> getSchemaMap() {
        return SCHEMAS;
    }

    @Override
    public void close() {
        // TODO: v2 may not need these classes to be Providers
    }

    @Override
    public String getSchema() {
        throw new UnsupportedOperationException("not needed by v2, and does not seem to work well with polymorphic types");
    }

    @Override
    public Class<BaseClientRepresentation> getResourceType() {
        throw new UnsupportedOperationException("not needed by v2");
    }

    @Override
    public Long count(SearchOptions searchRequest, int resourceSize) {
        throw new UnsupportedOperationException("not needed by v2");
    }

    @Override
    public Expression<?> getAttributeExpression(Attribute<?, ?> attribute, CriteriaBuilder cb, Root<?> root, Subquery<?> subquery) {
        if ("roles".equals(attribute.getName())) {
            Root<RoleEntity> role = subquery.from(RoleEntity.class);
            subquery.where(cb.equal(role.get("clientId"), root.get("id")));
            return role.get("name");
        } else if ("auth.method".equals(attribute.getName())) {
            return cb.selectCase().when(cb.and(cb.equal(root.get("protocol"), OIDCClientRepresentation.PROTOCOL),
                    cb.isFalse(root.get("publicClient"))), root.get("clientAuthenticatorType"));
        }
        return null;
    }

    @Override
    protected String getModelId(BaseClientRepresentation resource) {
        return resource.getClientId();
    }

    @Override
    protected BaseClientRepresentation onCreate(BaseClientRepresentation client) {
        return onCreateOrUpdate(client, null, "PUT".equals(getHttpMethod()) ?  PutClient.class : CreateClient.class);
    }

    @Override
    protected BaseClientRepresentation onUpdate(ClientModel model, BaseClientRepresentation client) {
        return onCreateOrUpdate(client, model, "PATCH".equals(getHttpMethod()) ? PatchClient.class : PutClient.class);
    }
    
    private String getHttpMethod() {
        // TODO: based upon the assumption that this class is used only from the v2 endpoints
        // if that assumption ever breaks, we'll either need to provide this in the method signatures (changing the scim
        // contract) or introduce a thread local to differentiate the behavior
        return session.getContext().getHttpRequest().getHttpMethod();
    }
    
    private BaseClientRepresentation onCreateOrUpdate(BaseClientRepresentation client, ClientModel model, Class<?> context) {
        boolean create = model == null;
        validateUnknownFields(client);
        if (isBlank(client.getProtocol())) {
            throw ProblemException.invalid("protocol", "is required");
        }
        BaseClientModelSchema schema = getSchema(client.getProtocol());
        if (create && context == PutClient.class && client.getUuid() != null && realm.getClientById(client.getUuid()) != null) {
            throw new ProblemException(ProblemType.CONFLICT, "uuid already exists, but with a different clientId");
        }
        if (!create && !Objects.equals(model.getProtocol(), client.getProtocol())) {
            // TODO: duplicates the validation logic, but needs to be done here because the class type is expected to match the protocol
            // an alternative would be to make the FieldResolver use the class, rather than the protocol to get the schema
            throw ProblemException.invalid("protocol", "cannot be changed for an existing client");
        }
        validator.validate(client, context, Default.class);
        var proposedRepresentation = getProposedOldRepresentation(realm, client, schema);
        if (create) {
            proposedRepresentation.setFullScopeAllowed(false);
        }
        if (!create && client instanceof OIDCClientRepresentation oidc && oidc.getLoginFlows() == null) {
            proposedRepresentation.setStandardFlowEnabled(model.isStandardFlowEnabled());
            proposedRepresentation.setImplicitFlowEnabled(model.isImplicitFlowEnabled());
            proposedRepresentation.setDirectAccessGrantsEnabled(model.isDirectAccessGrantsEnabled());
            proposedRepresentation.setServiceAccountsEnabled(model.isServiceAccountsEnabled());
        }
        if (client instanceof SAMLClientRepresentation samlClient) {
            proposedRepresentation.setStandardFlowEnabled(null);
            proposedRepresentation.setFrontchannelLogout(samlClient.getFrontChannelLogout());
        }
        ClientRepresentation before = JsonSerialization.mapper.convertValue(proposedRepresentation, ClientRepresentation.class);

        try {
            if (create) {
                session.clientPolicy().triggerOnEvent(new AdminClientRegisterContext(proposedRepresentation, permissions.adminAuth()));
                // Add basic attributes
                model = realm.addClient(client.getClientId());
                model.setProtocol(client.getProtocol());
            }
    
            // Generate random secret if applicable
            String currentSecret = generateClientSecretIfNeeded(client, model, context == PatchClient.class);
            if (!create) {
                session.clientPolicy().triggerOnEvent(new AdminClientUpdateContext(proposedRepresentation, model, permissions.adminAuth()));
            }
            schema.populate(model, client);
            if (create) {
                setupClientDefaults(client, model, proposedRepresentation);
            }
            try {
                applyPolicyChanges(before, proposedRepresentation, model);
            } catch (ClientTypeException e) {
                // a policy write conflicting with a client type constraint is rejected, like the
                // classic Admin REST API maps ClientTypeException to a bad request
                throw new ProblemException(ProblemType.VALIDATION_FAILED, e.getMessage());
            }

            // Validate the fully populated model
            ValidationUtil.validateClient(session, model, create, r -> {
                session.getTransactionManager().setRollbackOnly();
                throw ProblemException.invalid(r.getErrors().stream()
                        .map(e -> new ProblemDetail.Violation(schema.toApiFieldName(e.getFieldId()), e.getMessage()))
                        .toList());
            });
            
            model.updateClient(); // this is fired for both create and update in RepresentationToModel

            if (create) {
                session.clientPolicy().triggerOnEvent(new AdminClientRegisteredContext(model, permissions.adminAuth()));
            } else {
                ClientModelContext updatedContext = currentSecret != null
                        ? new ClientSecretRotationContext(proposedRepresentation, model, currentSecret, permissions.adminAuth())
                        : new AdminClientUpdatedContext(proposedRepresentation, model, permissions.adminAuth());
                session.clientPolicy().triggerOnEvent(updatedContext);

                if (!Boolean.TRUE.equals(session.removeAttribute(ClientSecretConstants.CLIENT_SECRET_ROTATION_ENABLED))) {
                    OIDCClientSecretConfigWrapper.fromClientModel(model).removeClientSecretRotationInfo();
                }
            }
                    
            // Setup roles
            handleRoles(model, client.getRoles());
    
            // OIDC specific
            if (client instanceof OIDCClientRepresentation oidcClient) {
                handleServiceAccount(model, oidcClient);
            }
    
            EntityManagers.flush(session, false); // flush to ensure the timestamps are updated
            fireAdminEvent(create ? OperationType.CREATE : OperationType.UPDATE, schema.fromModel(model));
            return schema.fromModel(model);
        } catch (ClientPolicyException e) {
            throw new ProblemException(ProblemType.POLICY_VIOLATION, e.getErrorDetail());
        }
    }
    
    private void setupClientDefaults(BaseClientRepresentation client, ClientModel model, ClientRepresentation proposedRepresentation) {
        LoginProtocolFactory factory = (LoginProtocolFactory) session.getKeycloakSessionFactory()
                .getProviderFactory(LoginProtocol.class, client.getProtocol());
        if (factory != null) {
            factory.setupClientDefaults(proposedRepresentation, model);
        }
        if (client instanceof OIDCClientRepresentation oidcClient
                && oidcClient.getAuth() != null
                && !isClientSecret(oidcClient.getAuth().getMethod())
                && isBlank(oidcClient.getAuth().getSecret())) {
            // OIDCLoginProtocolFactory generates a secret for every confidential client, while Admin API v2
            // only uses secrets with secret-based authentication methods.
            model.setSecret(null);
        }
    }
        
    @Override
    protected boolean onDelete(ClientModel client) {
        ClientManager clientManager = new ClientManager(new RealmManager(session));
        // checked before the client policies, as the delete cannot succeed whatever they decide
        if (clientManager.isInternalClient(realm.getName(), client.getClientId())) {
            throw new ProblemException(ProblemType.VALIDATION_FAILED, "Built-in clients cannot be deleted");
        }

        try {
            session.clientPolicy().triggerOnEvent(new AdminClientUnregisterContext(client, permissions.adminAuth()));
        } catch (ClientPolicyException e) {
            throw new ProblemException(ProblemType.POLICY_VIOLATION, e.getErrorDetail());
        }

        var clientRepresentation = fromModel(client);

        if (clientManager.removeClient(realm, client)) {
            fireAdminEvent(OperationType.DELETE, clientRepresentation);
        } else {
            // likely already deleted, but that's not guaranteed so a 400 will be reported - which is consistent with scim
            throw new ProblemException(ProblemType.VALIDATION_FAILED, "Could not delete client");
        }
        
        return true; // TODO: v2 throws a ProblemException rather than returning false - that provides a proper message
    }

    /**
     * Fires a v2 admin event for client operations
     *
     * @param operationType  the type of operation (CREATE, UPDATE, DELETE)
     * @param representation the v2 representation of the client
     */
    protected void fireAdminEvent(OperationType operationType, BaseClientRepresentation representation) {
        adminEventBuilder
                .operation(operationType)
                .resourcePath(session.getContext().getUri())
                .representation(representation)
                .success();
    }

    @Override
    protected Stream<ClientModel> getModels(SearchOptions searchOptions) {
        permissions.clients().requireList();
        if (!AdminPermissionsSchema.SCHEMA.isAdminPermissionsEnabled(realm) && !permissions.clients().canView()) {
            // TODO: this requires memory based post processing, which defers the slicing operation
            // meaning that all clients could be iterated in the worst case - may be allowable only if we eventually allow
            // unlimited limit values
            throw new ForbiddenException(); 
        }
        
        // TODO: this validation could be pulled up to the rest layer and/or combinded with scim
        validateFields(searchOptions.getAttributes().stream(), ClientResourceTypeProvider::isKnownField,
                "fields", "%s is an unknown field");
        validateFields(searchOptions.getSort().stream().map(SortField::fieldName),
                field -> ClientSortField.fromApiName(field).isPresent(), "sort", "%s is not a sortable field");

        try {
            try {
                searchOptions.getFilterContext();
            } catch (ScimFilterException e) {
                // the parser message is not meant for clients, and describes tokens rather than the expression
                throw ProblemException.invalid("q", "The 'q' filter expression is not valid");
            }
            if (searchOptions.getFilterContext() != null) {
                QueryParseUtils.validate(searchOptions.getFilterContext());
            }
            
            EntityManager em = session.getProvider(JpaConnectionProvider.class).getEntityManager();
            CriteriaBuilder cb = em.getCriteriaBuilder();
            CriteriaQuery<ClientEntity> query = cb.createQuery(ClientEntity.class);
            Root<ClientEntity> root = query.from(ClientEntity.class);
            query.select(root);

            List<jakarta.persistence.criteria.Predicate> predicates = new ArrayList<>();
            predicates.add(cb.equal(root.get("realmId"), realm.getId()));
            predicates.add(root.get("protocol").in(OIDCClientRepresentation.PROTOCOL, SAMLClientRepresentation.PROTOCOL));
            predicates.addAll(AdminPermissionsSchema.SCHEMA.applyAuthorizationFilters(
                    session, AdminPermissionsSchema.CLIENTS, realm, cb, query, root));

            ScimJPAPredicateEvaluator evaluator = new ScimJPAPredicateEvaluator(
                    this, this.getSchemas(), cb, query, root);
            if (searchOptions.getFilterContext() != null) {
                predicates.add(evaluator.visit(searchOptions.getFilterContext()).predicate());
            }

            var q = query.where(predicates.toArray(jakarta.persistence.criteria.Predicate[]::new));
            var orders = new ArrayList<>(searchOptions.getSort().stream().map(sortOption -> {
                String field = this.getSchemas().stream()
                        .map(s -> s.getAttributeByPath(sortOption.fieldName()))
                        .map(Attribute::getModelAttributeName).findFirst().orElseThrow();
                return sortOption.order().isAscending() ? cb.asc(root.get(field)) : cb.desc(root.get(field));
            }).toList());

            // add default sort by clientId - TODO: does this need to be done for every query
            if (searchOptions.getSort().stream().noneMatch(sortOption -> "clientId".equals(sortOption.fieldName()))) {
                orders.add(cb.asc(root.get("clientId")));
            }

            q.orderBy(orders);

            // Only the validation and building of the query are covered by the catch below. The stream is lazy: the
            // rows are fetched and the clients are loaded while the response is serialized, so a failure there is
            // neither caused by q nor reported as a problem.
            return closing(paginateQuery(em.createQuery(q), searchOptions.getStartIndex(), searchOptions.getCount()).getResultStream()
                    // Resolve through the provider to preserve adapter augmentation behavior.
                    .map(clientEntity -> session.clients().getClientById(realm, clientEntity.getId()))
                    .filter(Objects::nonNull)); // TODO: none of the clients should be null, this is more indicative of a potential problem
        } catch (ClientQueryException | ScimFilterException e) {
            throw ProblemException.invalid("q", e.getMessage());
        }
    }
    
    // TODO: still need to have well defined handling for polymorphic fields
    private void validateFields(Stream<String> fields, Predicate<String> fieldValidator, String parameter, String message) {
        fields.forEach(field -> {
            if (!fieldValidator.test(field)) {
                throw ProblemException.invalid(parameter, message.formatted(field));
            }
        });
    }
    
    @Override
    public ClientModel getModel(String id) {
        return realm.getClientByClientId(id);
    }

    @Override
    protected String getRealmResourceType() {
        return AdminPermissionsSchema.CLIENTS_RESOURCE_TYPE;
    }

    @Override
    protected void populate(ClientModel model, BaseClientRepresentation resource) {
        // TODO: not currently used - see the logic in onCreateOrUpdate instead as the population is contextual. This may need to be refined later.
        // could also introduce more logic into BaseResourceTypeProvider to control when this is invoked
    }
    
    @Override
    protected BaseClientRepresentation createResourceTypeInstance(ClientModel model, List<String> attributes,
            List<String> excludedAttributes) {
        BaseClientRepresentation result = populateFromSchema(getReadSchema(model.getProtocol()), model, attributes, excludedAttributes);
        if (!permissions.clients().canManage(model)) {
            result = StripSecretsUtilsV2.stripSecrets(session, result);
        }
        return result;
    }
    
    private static <R extends BaseClientRepresentation> R populateFromSchema(
            BaseClientModelSchema<R> schema, ClientModel client, List<String> includeFields, List<String> excludedFields) {
        R rep = schema.createRepresentation();
        schema.populate(rep, client, includeFields, excludedFields);
        return rep;
    }

    public static boolean isKnownField(String fieldPath) {
        return SCHEMAS.values().stream().anyMatch(schema -> schema.getAttributeByPath(fieldPath) != null);
    }

    @SuppressWarnings("unchecked")
    public static Object resolveField(String fieldPath, BaseClientRepresentation client) {
        String protocol = client.getProtocol();
        BaseClientModelSchema schema = protocol != null ? SCHEMAS.get(protocol) : null;
        if (schema != null) {
            return schema.getRepresentationValue(client, fieldPath);
        }
        return null;
    }

    public static BaseClientRepresentation fromModel(ClientModel client) {
        return getReadSchema(client.getProtocol()).fromModel(client);
    }

    private static BaseClientModelSchema<? extends BaseClientRepresentation> getReadSchema(String protocol) {
        BaseClientModelSchema<? extends BaseClientRepresentation> schema = protocol != null ? SCHEMAS.get(protocol) : null;
        return schema != null ? schema : BASE_SCHEMA;
    }
    
    /**
     * Creates a temporary client to convert BaseClientRepresentation to ClientRepresentation.
     * Required because client policy contexts expect ClientRepresentation (v1), but there's no
     * direct converter from BaseClientRepresentation (v2 API).
     * <p>
     * For more details, see the <a href="https://github.com/keycloak/keycloak/issues/47576">keycloak#47576</a>.
     */
    private ClientRepresentation getProposedOldRepresentation(RealmModel realm, BaseClientRepresentation client, BaseClientModelSchema schema) {
        String clientId = client.getClientId();
        SimpleClientModel tempModel = new SimpleClientModel("", realm);
        schema.populate(tempModel, client);
        var proposedRepresentation = ModelToRepresentation.toRepresentation(tempModel, session);
        proposedRepresentation.setClientId(clientId);
        proposedRepresentation.setId(null);
        // Clear fields that are not part of the v2 representation so ModelToRepresentation defaults
        // (e.g. false / 0 / empty collections) do not mask executor writes or misrepresent omitted fields
        proposedRepresentation.setFullScopeAllowed(null);
        proposedRepresentation.setConsentRequired(null);
        proposedRepresentation.setAlwaysDisplayInConsole(null);
        proposedRepresentation.setBearerOnly(null);
        proposedRepresentation.setNotBefore(null);
        proposedRepresentation.setNodeReRegistrationTimeout(null);
        proposedRepresentation.setDefaultClientScopes(null);
        proposedRepresentation.setOptionalClientScopes(null);
        proposedRepresentation.setProtocolMappers(null);
        proposedRepresentation.setAuthenticationFlowBindingOverrides(null);
        proposedRepresentation.setRegisteredNodes(null);
        if (client.getRedirectUris() == null) {
            proposedRepresentation.setRedirectUris(null);
        }
        if (client instanceof OIDCClientRepresentation oidc) {
            if (oidc.getAuth() == null) {
                proposedRepresentation.setClientAuthenticatorType(null);
            }
            if (oidc.getWebOrigins() == null) {
                proposedRepresentation.setWebOrigins(null);
            }
        } else {
            proposedRepresentation.setServiceAccountsEnabled(null);
        }
        return proposedRepresentation;
    }

    /**
     * Applies to the model the changes client policy executors made on the proposed
     * representation, detected via a diff against the pre-event snapshot.
     * <p>
     * In accordance with Keycloak client policy executor behavior across Admin API v1 and v2,
     * only non-null field writes and attribute additions/changes made by executors are persisted
     * (a {@code null} value indicates omitting an override rather than resetting the field).
     * The computed {@code realm_client} attribute is excluded, matching classic client updates.
     * The model update and event publishing are left to the caller in {@code onCreateOrUpdate},
     * so they fire once.
     * <p>
     * Note: Client policies are triggered with classic {@link ClientRepresentation} objects
     * as a stopgap until <a href="https://github.com/keycloak/keycloak/issues/47576">keycloak#47576</a>
     * decouples client policies from representation DTOs.
     */
    private void applyPolicyChanges(ClientRepresentation before, ClientRepresentation after, ClientModel model) {
        if (!Objects.equals(before.getName(), after.getName()) && after.getName() != null) {
            model.setName(after.getName());
        }
        if (!Objects.equals(before.getDescription(), after.getDescription()) && after.getDescription() != null) {
            model.setDescription(after.getDescription());
        }
        if (!Objects.equals(before.getRootUrl(), after.getRootUrl()) && after.getRootUrl() != null) {
            model.setRootUrl(after.getRootUrl());
        }
        if (!Objects.equals(before.getAdminUrl(), after.getAdminUrl()) && after.getAdminUrl() != null) {
            model.setManagementUrl(after.getAdminUrl());
        }
        if (!Objects.equals(before.getBaseUrl(), after.getBaseUrl()) && after.getBaseUrl() != null) {
            model.setBaseUrl(after.getBaseUrl());
        }
        if (!Objects.equals(before.isEnabled(), after.isEnabled()) && after.isEnabled() != null) {
            model.setEnabled(after.isEnabled());
        }
        if (!Objects.equals(before.isAlwaysDisplayInConsole(), after.isAlwaysDisplayInConsole()) && after.isAlwaysDisplayInConsole() != null) {
            model.setAlwaysDisplayInConsole(after.isAlwaysDisplayInConsole());
        }
        if (!Objects.equals(before.isBearerOnly(), after.isBearerOnly()) && after.isBearerOnly() != null) {
            model.setBearerOnly(after.isBearerOnly());
        }
        if (!Objects.equals(before.isPublicClient(), after.isPublicClient()) && after.isPublicClient() != null) {
            model.setPublicClient(after.isPublicClient());
        }
        if (!Objects.equals(before.getNotBefore(), after.getNotBefore()) && after.getNotBefore() != null) {
            model.setNotBefore(after.getNotBefore());
        }
        if (!Objects.equals(before.getNodeReRegistrationTimeout(), after.getNodeReRegistrationTimeout()) && after.getNodeReRegistrationTimeout() != null) {
            model.setNodeReRegistrationTimeout(after.getNodeReRegistrationTimeout());
        }
        if (!Objects.equals(before.isFullScopeAllowed(), after.isFullScopeAllowed()) && after.isFullScopeAllowed() != null) {
            model.setFullScopeAllowed(after.isFullScopeAllowed());
        }
        if (!Objects.equals(before.isConsentRequired(), after.isConsentRequired()) && after.isConsentRequired() != null) {
            model.setConsentRequired(after.isConsentRequired());
        }
        if (!Objects.equals(before.isStandardFlowEnabled(), after.isStandardFlowEnabled()) && after.isStandardFlowEnabled() != null) {
            model.setStandardFlowEnabled(after.isStandardFlowEnabled());
        }
        if (!Objects.equals(before.isImplicitFlowEnabled(), after.isImplicitFlowEnabled()) && after.isImplicitFlowEnabled() != null) {
            model.setImplicitFlowEnabled(after.isImplicitFlowEnabled());
        }
        if (!Objects.equals(before.isDirectAccessGrantsEnabled(), after.isDirectAccessGrantsEnabled()) && after.isDirectAccessGrantsEnabled() != null) {
            model.setDirectAccessGrantsEnabled(after.isDirectAccessGrantsEnabled());
        }
        if (!Objects.equals(before.isFrontchannelLogout(), after.isFrontchannelLogout()) && after.isFrontchannelLogout() != null) {
            model.setFrontchannelLogout(after.isFrontchannelLogout());
        }
        if (!Objects.equals(before.isServiceAccountsEnabled(), after.isServiceAccountsEnabled()) && after.isServiceAccountsEnabled() != null) {
            model.setServiceAccountsEnabled(after.isServiceAccountsEnabled());
            ClientManager.updateClientServiceAccount(session, model, after.isServiceAccountsEnabled());
        }
        if (!Objects.equals(before.getClientAuthenticatorType(), after.getClientAuthenticatorType()) && after.getClientAuthenticatorType() != null) {
            model.setClientAuthenticatorType(after.getClientAuthenticatorType());
        }
        if (!Objects.equals(before.getRedirectUris(), after.getRedirectUris()) && after.getRedirectUris() != null) {
            // like the classic client update, null and blank redirect uris are filtered out
            // (RepresentationToModel.filterEmptyValues)
            model.setRedirectUris(after.getRedirectUris().stream()
                    .filter(uri -> uri != null && !uri.isBlank())
                    .collect(Collectors.toSet()));
        }
        if (!Objects.equals(before.getWebOrigins(), after.getWebOrigins()) && after.getWebOrigins() != null) {
            model.setWebOrigins(after.getWebOrigins().stream()
                    .filter(origin -> origin != null && !origin.isBlank())
                    .collect(Collectors.toSet()));
        }
        if (!Objects.equals(before.getDefaultClientScopes(), after.getDefaultClientScopes())
                || !Objects.equals(before.getOptionalClientScopes(), after.getOptionalClientScopes())) {
            applyClientScopes(after, model);
        }
        if (!Objects.equals(before.getProtocolMappers(), after.getProtocolMappers()) && after.getProtocolMappers() != null) {
            RepresentationToModel.updateClientProtocolMappers(after, model);
        }
        if (!Objects.equals(before.getAuthenticationFlowBindingOverrides(), after.getAuthenticationFlowBindingOverrides()) && after.getAuthenticationFlowBindingOverrides() != null) {
            applyAuthenticationFlowBindingOverrides(after.getAuthenticationFlowBindingOverrides(), model);
        }
        if (!Objects.equals(before.getRegisteredNodes(), after.getRegisteredNodes()) && after.getRegisteredNodes() != null) {
            applyRegisteredNodes(after.getRegisteredNodes(), model);
        }
        applyChangedAttributes(before.getAttributes(), after.getAttributes(), model);
    }

    private void applyClientScopes(ClientRepresentation after, ClientModel model) {
        ClientRepresentation scopesRep = new ClientRepresentation();
        if (after.getDefaultClientScopes() != null) {
            scopesRep.setDefaultClientScopes(after.getDefaultClientScopes());
        } else {
            scopesRep.setDefaultClientScopes(new ArrayList<>(model.getClientScopes(true).keySet()));
        }
        if (after.getOptionalClientScopes() != null) {
            scopesRep.setOptionalClientScopes(after.getOptionalClientScopes());
        } else {
            scopesRep.setOptionalClientScopes(new ArrayList<>(model.getClientScopes(false).keySet()));
        }
        RepresentationToModel.updateClientScopes(scopesRep, model);
    }

    private void applyAuthenticationFlowBindingOverrides(Map<String, String> overrides, ClientModel model) {
        if (overrides == null) {
            return;
        }
        for (Map.Entry<String, String> entry : overrides.entrySet()) {
            if (entry.getValue() == null || entry.getValue().isBlank()) {
                model.removeAuthenticationFlowBindingOverride(entry.getKey());
            } else {
                model.setAuthenticationFlowBindingOverride(entry.getKey(), entry.getValue());
            }
        }
    }

    private void applyRegisteredNodes(Map<String, Integer> nodes, ClientModel model) {
        if (nodes == null) {
            return;
        }
        for (Map.Entry<String, Integer> entry : nodes.entrySet()) {
            String nodeKey = entry.getKey();
            if (nodeKey.startsWith("[") && nodeKey.endsWith("]")) {
                nodeKey = nodeKey.substring(1, nodeKey.length() - 1);
            }
            model.registerNode(nodeKey, entry.getValue());
        }
    }

    private void applyChangedAttributes(Map<String, String> before, Map<String, String> after, ClientModel model) {
        if (after == null) {
            return;
        }
        for (Map.Entry<String, String> entry : after.entrySet()) {
            String key = entry.getKey();
            // the classic client update excludes the computed realm_client attribute
            // (RepresentationToModel.updateClientProperties), and so does applying the executor
            // changes here
            if (Constants.REALM_CLIENT.equals(key)) {
                continue;
            }
            String value = entry.getValue();
            String valueBefore = before == null ? null : before.get(key);
            if (value != null && !Objects.equals(valueBefore, value)) {
                model.setAttribute(key, value);
            }
        }
    }

    private String generateClientSecretIfNeeded(BaseClientRepresentation client, ClientModel model, boolean rotateSecret) {
        String currentSecret = null;
        if (client instanceof OIDCClientRepresentation oidcClient
                && OIDCClientRepresentation.PROTOCOL.equals(client.getProtocol())) {
            var auth = oidcClient.getAuth();
            if (auth != null && isClientSecret(auth.getMethod()) && isBlank(auth.getSecret())) {
                if (rotateSecret) {
                    currentSecret = model.getSecret(); // return current password for rotation
                    auth.setSecret(KeycloakModelUtils.generateSecret(model));
                } else {
                    // for non-rotation, only create the secret if it doesn't already exist
                    if (!isBlank(model.getSecret())) {
                        auth.setSecret(model.getSecret());
                    } else {
                        auth.setSecret(KeycloakModelUtils.generateSecret(model));
                    }
                }
            }
        }
        return currentSecret;
    }

    /**
     * Declaratively manage client roles - ensures the client has exactly the roles specified in 'rolesFromRep'
     * <p>
     * Role events are intentionally not fired here, the client event carries the change.
     */
    protected void handleRoles(ClientModel client, Set<String> rolesFromRep) {
        Set<String> desiredRoleNames = Optional.ofNullable(rolesFromRep)
                .orElse(Collections.emptySet());

        Set<String> currentRoleNames = roleService.list(client, null, null, null)
                .map(RoleModel::getName)
                .collect(Collectors.toSet());

        // Add missing roles (in desiredRoleNames but not in currentRoleNames)
        desiredRoleNames.stream()
                .filter(roleName -> !currentRoleNames.contains(roleName))
                .forEach(roleName -> roleService.create(client, roleName, "", null));

        // Remove extra roles (in currentRoleNames but not in desiredRoleNames)
        currentRoleNames.stream()
                .filter(role -> !desiredRoleNames.contains(role))
                .forEach(roleName -> roleService.delete(client, roleName));
    }

    /**
     * Declaratively manage service account - enables/disables it and ensures it has exactly the roles specified (realm and client roles)
     * <p>
     * Applies mappings on the {@link UserModel} with the same permission checks as the Admin REST role-mapping resources, but without
     * routing through nested JAX-RS resources (which are not suited for in-process service calls).
     */
    protected void handleServiceAccount(ClientModel model, OIDCClientRepresentation rep) {
        boolean serviceAccountEnabled = model.isServiceAccountsEnabled();

        ClientManager.updateClientServiceAccount(session, model, serviceAccountEnabled);

        if (!serviceAccountEnabled) {
            return;
        }

        UserModel serviceAccountUser = new ClientManager(new RealmManager(session)).getServiceAccountUser(model)
                .orElseThrow(() -> new ProblemException(ProblemType.INTERNAL_ERROR, "Cannot find service account user"));

        RealmModel realm = model.getRealm();
        Set<String> desiredRoleNames = Optional.ofNullable(rep.getServiceAccountRoles()).orElse(Collections.emptySet());
        Set<RoleModel> currentRoles = serviceAccountUser.getRoleMappingsStream().collect(Collectors.toSet());
        Set<String> currentRoleNames = currentRoles.stream().map(RoleModel::getName).collect(Collectors.toSet());

        // serviceAccountRoles are plain names; client roles on this client are resolved before realm roles (name collisions favor the client).
        List<RoleModel> rolesToAdd = new ArrayList<>();
        for (String roleName : desiredRoleNames) {
            if (currentRoleNames.contains(roleName)) {
                continue;
            }
            RoleModel clientRole = model.getRole(roleName);
            RoleModel resolved = clientRole != null ? clientRole : realm.getRole(roleName);
            if (resolved == null) {
                throw ProblemException.invalid("serviceAccountRoles", "Cannot assign role to the service account as it does not exist");
            }
            rolesToAdd.add(resolved);
        }

        List<RoleModel> rolesToRemove = new ArrayList<>();
        for (RoleModel role : currentRoles) {
            if (!desiredRoleNames.contains(role.getName())) {
                rolesToRemove.add(role);
            }
        }

        if (rolesToAdd.isEmpty() && rolesToRemove.isEmpty()) {
            return;
        }

        permissions.users().requireMapRoles(serviceAccountUser);
        for (RoleModel role : rolesToAdd) {
            permissions.roles().requireMapRole(role);
            serviceAccountUser.grantRole(role);
        }
        for (RoleModel role : rolesToRemove) {
            permissions.roles().requireMapRole(role);
            serviceAccountUser.deleteRoleMapping(role);
        }
    }

    protected void validateUnknownFields(BaseClientRepresentation rep) {
        if (!rep.getAdditionalFields().isEmpty()) {
            throw ProblemException.invalid(rep.getAdditionalFields().keySet().stream()
                    .map(field -> new ProblemDetail.Violation(field, "unknown field"))
                    .toList());
        }
    }
    
    @SuppressWarnings("unchecked")
    public <R extends BaseClientRepresentation> BaseClientModelSchema<R> getSchema(String protocol) {
        BaseClientModelSchema<?> schema = protocol != null ? getSchemaMap().get(protocol) : null;
        if (schema == null) {
            throw ProblemException.invalid("protocol", "unsupported client protocol: " + protocol);
        }
        return (BaseClientModelSchema<R>) schema;
    }
    
    public AdminPermissionEvaluator getPermissions() {
        return permissions;
    }

}
