# AccountManagerService7 — Deep Reference (explanatory tour)

> Moved out of `.claude/rules/service7-reference.md` on 2026-09-29 so that the always-loaded rules
> file carries only non-derivable gotchas. This is the walkthrough of the REST layer: Jersey
> configuration, JAAS/JWT authentication flow, the route tables for every service, WebSocket
> messaging, web.xml/JAAS configuration, error and request formats, query building, pagination,
> Objects7 integration, utility services and integration-testing patterns. Not auto-loaded.

# AccountManagerService7 - REST Service Layer

This document describes the REST service layer built on top of AccountManagerObjects7.

## Overview

AccountManagerService7 is a Jersey-based REST API that exposes AccountManagerObjects7 functionality. It provides:
- RESTful CRUD operations for any model type
- JAAS-based authentication with JWT token support
- Path-based resource access
- WebSocket real-time messaging
- Role-based endpoint authorization

## Architecture

### Jersey Configuration

The REST services are configured via `RestServiceConfig` which extends `ResourceConfig`:

```java
// RestServiceConfig.java
public class RestServiceConfig extends ResourceConfig {
    public RestServiceConfig() {
        packages("org.cote.rest.services");
        register(RolesAllowedDynamicFeature.class);  // Enables @RolesAllowed
        register(MultiPartFeature.class);            // File uploads
    }
}
```

### Authentication Flow

#### 1. JAAS Login Module

Authentication uses a custom JAAS module (`AM7LoginModule`) that:
- Validates credentials against AM7 user records
- Supports password and token-based authentication
- Integrates with the PolicyContext for authorization

```
Login Request → AM7LoginModule → Credential Verification → Principal Creation
```

#### 2. JWT Token Filter

The `TokenFilter` intercepts requests to validate Bearer tokens:

```java
// TokenFilter.java - Request filter for JWT validation
@Provider
@Priority(Priorities.AUTHENTICATION)
public class TokenFilter implements ContainerRequestFilter {
    @Override
    public void filter(ContainerRequestContext ctx) {
        String auth = ctx.getHeaderString(HttpHeaders.AUTHORIZATION);
        if (auth != null && auth.startsWith("Bearer ")) {
            String token = auth.substring(7);
            // Validate JWT and set security context
        }
    }
}
```

#### 3. Token Types

Two token types are supported:
- **JWT Tokens**: Standard JSON Web Tokens for API access
- **API Tokens**: Stored in user credential records for long-lived access

### PathService - Path-Based Operations

`PathService` handles path-based resource access:

| Endpoint | Method | Description |
|----------|--------|-------------|
| `/path/find/{type}/{path}` | GET | Find by path |
| `/path/make/{type}/{path}` | GET | Find or create path |
| `/path/list/{type}/{path}` | GET | List children at path |

Paths follow the pattern: `/{organizationPath}/.../{resourcePath}`

Example:
```
GET /rest/path/find/data.group/Development/Home/Data
```

### ListService - Pagination

`ListService` provides optimized pagination endpoints:

> **Route tables in this section corrected 2026-12-21** against the `@Path` annotations
> (`ListService`, `AuthorizationService`, `LoginService`, `LogoutService`, `PrincipalService`,
> `CredentialService`); the earlier tables listed routes that do not exist.

| Endpoint | Method | Description |
|----------|--------|-------------|
| `/list/{type}/{objectId}/{startIndex}/{count}` | GET | Page of records under a container (`objectId`) |
| `/list/{type}/{objectId}/{fields}/{startIndex}/{count}` | GET | Same, with a comma-separated field projection |
| `/list/{type}/{objectId}/count` | GET | Count of records under the container |
| `/list/{type}/{objectId}/members/{actorType}/{startIndex}/{count}` | GET | Page of members of a container |

Returns `QueryResult` containing:
- `results` - Array of records
- `count` - Total matching records
- `startRecord` - Current offset
- `recordCount` - Page size

### AuthorizationService - Access Control

`AuthorizationService` manages role/permission membership:

| Endpoint | Method | Description |
|----------|--------|-------------|
| `/authorization/{type}/{objectId}/member/{fieldName}/{actorType}/{actorId}/{true\|false}` | GET | Add (`true`) or remove (`false`) a member |
| `/authorization/{type}/{objectId}/{actorType}/count` | GET | Member count |
| `/authorization/{type}/{objectId}/{actorType}/{startIndex}/{count}` | GET | Page of members |
| `/authorization/{type}/stats/{participantType}/{containerId}/{limit}` | GET | Membership stats |
| `/authorization/{type}/trace/{true\|false}` | GET | Toggle PBAC trace (`PolicyUtil.setTrace`) |

### LoginService - Authentication

`LoginService` handles authentication; session end and principal info live in their own services:

| Endpoint | Method | Description |
|----------|--------|-------------|
| `/login` | POST | Authenticate user (credential JSON) |
| `/login/time` | GET | Server time |
| `/login/jwt/authenticate` | POST | Authenticate and return a JWT |
| `/login/jwt/validate` | POST | Validate a JWT |
| `/login/jwt/test` | GET | Token test |
| `/logout` | GET | End session (`LogoutService`) |
| `/principal` | GET | Current principal (`PrincipalService`; also `/principal/application`, `/principal/person`, `/principal/anonymous`) |
| `/credential/token` | GET | API token for an `api`/`admin`-role caller (`CredentialService`) |

There is no `/login/token` or `/login/refresh` route.

**Token Response**:
```json
{
    "token": "eyJhbG...",
    "organizationPath": "/Development",
    "userName": "admin"
}
```

### Media / files (servlets, not a REST service)

> **Corrected 2026-12-21:** an earlier revision documented a `ResourceService` with `/resource/...`
> routes. No such class exists in Service7. Media is served by plain servlets in `org.cote.servlets`,
> mapped in `WEB-INF/web.xml`: `MediaServlet` (`/media/*`), `ThumbnailServlet` (`/thumbnail/*`),
> `MediaFormServlet` (`/mediaForm`, upload), `ArticleServlet` (`/article/*`), `DWACServlet` (`/dwac/*`);
> helpers `util/MediaUtil.java` / `MediaOptions.java`. Read those classes for the exact URL shapes.

## WebSocket Services

### WebSocketService

Real-time messaging via WebSocket at `/wss/`:

**Features**:
- Session management per user
- Chat messaging between users
- Real-time notifications
- Audio streaming support

**Message Format**:
```json
{
    "action": "message|chat|audio|subscribe",
    "target": "userId or channelId",
    "data": { ... }
}
```

**Session Handling**:
```java
@OnOpen
public void onOpen(Session session, @PathParam("uid") String uid) {
    // Register session for user
    sessions.put(uid, session);
}

@OnMessage
public void onMessage(String message, Session session) {
    // Route message to target user/channel
}
```

## Configuration

### web.xml Parameters

Key context parameters in `web.xml`:

| Parameter | Description |
|-----------|-------------|
| `auth.provider` | Authentication provider class |
| `ssl.binary` | SSL certificate path |
| `ssl.private.path` | Private key path |
| `am7.admin.password` | Initial admin password |
| `am7.db.url` | Database JDBC URL |
| `am7.db.user` | Database username |
| `am7.db.password` | Database password |

### Security Constraints

Security constraints define role-based access:

```xml
<security-constraint>
    <web-resource-collection>
        <web-resource-name>API</web-resource-name>
        <url-pattern>/rest/*</url-pattern>
    </web-resource-collection>
    <auth-constraint>
        <role-name>ApiUser</role-name>
    </auth-constraint>
</security-constraint>
```

### JAAS Configuration

The JAAS login configuration (`login.config`):

```
AM7 {
    org.cote.accountmanager.jaas.AM7LoginModule required;
};
```

## Common Patterns

### Error Handling

Services return standard HTTP status codes:
- `200` - Success
- `400` - Bad request (invalid parameters)
- `401` - Unauthorized (authentication required)
- `403` - Forbidden (insufficient permissions)
- `404` - Not found
- `500` - Internal server error

Error responses include a message body:
```json
{
    "error": true,
    "message": "Record not found"
}
```

### Request/Response Format

All requests and responses use JSON (application/json):

```java
@POST
@Consumes(MediaType.APPLICATION_JSON)
@Produces(MediaType.APPLICATION_JSON)
public Response createRecord(String jsonBody) {
    BaseRecord record = RecordDeserializer.fromJson(jsonBody);
    // ... process
    return Response.ok(RecordSerializer.toJson(result)).build();
}
```

### Query Building

Build queries programmatically via the API:

```java
// Client-side query construction
Query query = new Query();
query.setType("data.group");
query.field("name", ComparatorEnumType.EQUALS, "MyGroup");
query.field("groupPath", ComparatorEnumType.LIKE, "/Home/%");

// Send as Base64-encoded parameter
String encoded = Base64.encode(RecordSerializer.toJson(query));
// GET /rest/model/data.group?query={encoded}
```

### Pagination Pattern

Standard pagination approach:

```java
// Request
GET /rest/list/data.group?startRecord=0&recordCount=25

// Response
{
    "results": [...],
    "count": 150,
    "startRecord": 0,
    "recordCount": 25
}

// Calculate pages: totalPages = ceil(count / recordCount)
```

## Integration with AccountManagerObjects7

The REST layer integrates with the objects layer through:

1. **AccessPoint**: All CRUD operations go through `AccessPoint` for PBAC enforcement
2. **ServiceUtil**: Provides the bridge between HTTP context and AM7 context
3. **RecordSerializer/Deserializer**: JSON conversion for request/response bodies
4. **Query System**: Complex queries are passed through and executed server-side
5. **Schema**: Model schemas drive serialization, deserialization, and field projection

**Important**: The REST layer does NOT bypass authorization. All operations respect PBAC rules.

## Utility Services

### StreamService

Streaming endpoint for large data:
- Chunked transfer encoding
- Progress callbacks
- Resume support

### CacheService

Cache management endpoints:
- Clear model caches
- Invalidate specific entries
- Cache statistics

### AdminService - Administrative maintenance (`/rest/admin`)

Transport for `AdminMaintenanceUtil` (Objects7) behind the Ux752 Admin panel (`/admin/system`, wired
from the **core** feature — not a toggleable feature id, so every organization's administrators get it
regardless of the org's stored feature set). Every route is `@RolesAllowed({"admin"})` **and** the util re-checks the
role membership in-process (org admin user, or SystemAdministrators / DataAdministrators /
AccountAdministrators). `system.audit` has no group/owner/access block, so these reads and deletes
bypass `AccessPoint` deliberately, after that explicit check. Scope is one boolean,
`allOrganizations`; an organization id is never accepted from the client, and the all-organizations
scope is refused (403) to anyone who is not an administrator **of the `/System` organization** — a
per-organization role (even `SystemAdministrators`) confines its holder to that organization.

| Endpoint | Method | Description |
|----------|--------|-------------|
| `/admin/scope` | GET | `{organizationId, organizationPath, allOrganizationsAllowed, organizations:[{id,path}]}` |
| `/admin/thumbnails/count?allOrganizations=` | GET | `{scope, total, organizations:[{id,path,count}]}` |
| `/admin/thumbnails?allOrganizations=` | DELETE | Wipe every `data.thumbnail` in scope (they regenerate on demand) |
| `/admin/audit/count?allOrganizations=` | GET | Same shape as thumbnails/count |
| `/admin/audit/search` | POST | Body `{allOrganizations, startRecord, recordCount, action, response, resourceType, subjectType, text, since, until}` (dates = epoch ms) → `io.queryResult`, newest first |
| `/admin/audit/{objectId}?allOrganizations=` | GET | `{audit:{...}, organizationPath, contextUser, subject, resource}`; 404 outside scope |
| `/admin/audit?allOrganizations=&days=N` | DELETE | Trim: delete records older than N days (N ≥ 1) |
| `/admin/audit?allOrganizations=&purge=true` | DELETE | Purge every record in scope (`days` and `purge` together, or neither → 400) |

Each destructive command is itself journaled as a PERMIT `DELETE` audit by the caller, so a purge
leaves exactly one record: the one that says who purged it. `system.audit` carries index hints
(`organizationId, createdDate`, `objectId`, `createdDate`) so these queries are index scans; on a
database created before the hints existed the indexes are built by `IOSystem.open()` on the next
startup (`CREATE INDEX IF NOT EXISTS`). Tests: `TestAdminService` (Service7, H2),
`TestAdminMaintenanceUtil` (Objects7, live DB, confined to `/Development/AdminMaintenance`),
`e2e/systemAdmin.spec.js` (Ux752, Docker stack).

### PolicyService — does not exist

> **Corrected 2026-12-21:** an earlier revision listed a `PolicyService` (policy evaluation / CRUD /
> simulation). No such class exists in Service7. Policy records go through the generic `ModelService`
> routes; membership/authorization operations and the PBAC trace switch are in `AuthorizationService`
> (`/authorization/{type}`, incl. `/authorization/{type}/trace/{true|false}`).

## Testing

### Integration Testing

Use the REST endpoints for integration testing:

```java
@Test
public void testModelCRUD() {
    // Create
    Response resp = target("/rest/model/data.group")
        .request()
        .header("Authorization", "Bearer " + token)
        .post(Entity.json(groupJson));
    assertEquals(200, resp.getStatus());

    // Read
    resp = target("/rest/model/data.group/" + id)
        .request()
        .header("Authorization", "Bearer " + token)
        .get();
    // ...
}
```

### Authentication Testing

Always test with proper authentication:
1. Obtain a JWT via `POST /rest/login/jwt/authenticate` (corrected 2026-12-21; there is no `/rest/login/token`)
2. Include `Authorization: Bearer <token>` header
3. Verify 401 responses for unauthenticated requests
4. Verify 403 responses for unauthorized operations
