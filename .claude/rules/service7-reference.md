---
paths:
  - "src/AccountManagerService7/**"
  - "src/AccountManagerUx752/**"
---

# AccountManagerService7 — REST Gotchas Reference

> The non-derivable parts of the REST layer. Behavioral rules are in `llm-conduct.md`;
> architecture/layering (Service7 is transport only, never bypasses PBAC) in `architecture.md`;
> cross-layer query/serialization/PATCH/foreign-model patterns in `model-api.md`. The lean
> orientation lives in `AccountManagerService7/CLAUDE.md`. The explanatory tour (Jersey config,
> JAAS/JWT flow, every service's route table, WebSocket, web.xml, error format, pagination,
> integration testing) was moved to `src/aiDocs/Service7Reference.md`.

## ServiceUtil - Principal Context

`ServiceUtil` provides utilities for accessing the authenticated user context:

```java
// Get the authenticated user from the request
BaseRecord user = ServiceUtil.getPrincipalUser(request);

// Get organization context
BaseRecord org = ServiceUtil.getOrganization(request, organizationPath);

// Build queries with pagination
Query query = ServiceUtil.getQuery(user, type, request);
query.setRequestRange(startIndex, recordCount);
```

**Important**: Always use `ServiceUtil.getPrincipalUser()` to get the current user. This handles:
- JWT token extraction and validation
- Session-based authentication fallback
- Anonymous user handling

## Core REST Services

### ModelService - Generic CRUD

`ModelService` (`@Path("/model")`) provides generic CRUD for any model type. Route table re-pinned
to `ModelService.java` `@Path`s on 2026-12-21 (the previous table listed `GET`/`PUT /model/{type}` and
`/model/{type}/path/{path}`, none of which exist):

| Endpoint | Method | Description |
|----------|--------|-------------|
| `/model` | POST | Create (body carries `schema`); returns identity fields only |
| `/model` | PATCH | Partial update: `schema` + identity + changed fields |
| `/model/search` | POST | Search/list — body is an `io.query` (see below) |
| `/model/search/count` | POST | Count for the same `io.query` body |
| `/model/{type}/{objectId}` | GET | Get by objectId (common fields) |
| `/model/{type}/{objectId}/full` | GET | Get by objectId with `planMost(true)` |
| `/model/{type}/{objectId}` | DELETE | Delete by objectId |
| `/model/{type}/user/{objectType}` | GET | User's root object of a type |
| `/model/{type}/{parentId}/{name}` | GET | Get by name within a parent |
| `/model/{type}/parent/{parentId}/{name}` | GET | Get grouped object by name within a parent |
| `/model/stream/{objectId}/{startIndex}/{length}` | GET | Stream segment |
| `/model/cleanup`, `/model/vacuum` | GET | Maintenance |

Paging is in the `io.query` body (`startRecord` / `recordCount`), not in query-string parameters.

## `/rest/model/search` request body

Always `"schema":"io.query"` — the bare `"schema":"query"` fails model lookup and the route silently 404s (see `troubleshooting.md`).

**Query JSON structure** (for POST to `/rest/model/search`):
```json
{
    "schema": "io.query",
    "type": "olio.char.person",
    "organizationId": 123,
    "request": ["id", "name", "objectId", "statistics"],
    "startRecord": 0,
    "recordCount": 25,
    "fields": [
        {
            "name": "name",
            "comparator": "LIKE",
            "value": "John%"
        }
    ]
}
```

**Key Query Properties**:

| Property | Description |
|----------|-------------|
| `type` | Model type to query (e.g., "data.group", "olio.char.person") |
| `request` | Array of field names to return (field projection) |
| `startRecord` | Pagination offset (0-based) |
| `recordCount` | Page size |
| `fields` | Array of field conditions (filters) |
| `sort` | ORDER BY keys: list of `{field, order}` (`io.sort`); invalid entries are logged and dropped — see `model-api.md` "Query sort" |
| `randomOrder` | `true` for ORDER BY random() (replaces the old `sortField:"random()"`) |

**Field Condition Properties**:

| Property | Description |
|----------|-------------|
| `name` | Field name to filter on |
| `comparator` | EQUALS, NOT_EQUALS, LIKE, GREATER_THAN, LESS_THAN, etc. |
| `value` | Value to compare against |

## Model API — query, serialization, PATCH & foreign models

> Relocated to `model-api.md` (default query fields, schema requirement, partial/full returns, field
> projection, `/full` endpoint, `toFullString`, deserializer modules, condensed fields, create response,
> list schema-loss, PATCH, nested foreign models, Olio full records).
