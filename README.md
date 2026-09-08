# tree-ware-kotlin-elasticsearch

Tree-ware `set` (write) and `get` (read) operators for Elasticsearch, mirroring
the two-layer structure of `tree-ware-kotlin-mysql`: pure request generation
plus a thin execution layer that issues requests to Elasticsearch.

## Usage

Create one index per meta-model entity, write a set-model, and read it back
with a search string:

```kotlin
val client: ElasticsearchClient = ...

// 1. Create indices (one per entity; every mapping carries an `entity_path_`
//    keyword field identifying the entity instance).
createIndices(client, metaModel)

// 2. Write a set-model with a single `_bulk` request (`_id` is the entity
//    path, so rewrites are idempotent).
val setResponse: Response = set(model, client)

// 3. Search all indices with a plain search string (`query_string` syntax)
//    and decode the hits into a response tree, grouped by `entity_path_`.
val responseModel = MutableEntityModel(rootEntityMeta, null)
val getResponse: Response = get("Atlantic", client, responseModel)
```

Pass `logRequests = true` to `createIndices`, `set`, or `get` to log the
requests before they are issued.

### Entity delegates

Entities stored as a single document value (instead of their own document) plug
in through `registerElasticsearchOperatorEntityDelegates`, mirroring
`registerMySqlOperatorEntityDelegates`. Geo-point support ships out of the box:
a `point` composition is mapped to the native `geo_point` type and stored inline
as `{"lat": ..., "lon": ...}`. Pass the registries explicitly:

```kotlin
val registry = OperatorEntityDelegateRegistry()
registerElasticsearchOperatorEntityDelegates(registry)

createIndices(client, metaModel, mappingEntityDelegates = registry.get(CreateIndexRequestsOperatorId))
set(model, client, setEntityDelegates = registry.get(SetOperatorId))
get(search, client, responseModel, getEntityDelegates = registry.get(GetOperatorId))
```

## Testing

- Unit tests run without Elasticsearch: `./gradlew test`.
- Live round-trip tests (`IntegrationTests`, tagged `integrationTest`) start
  their own single-node Elasticsearch 9.0.3 via testcontainers (needs Docker;
  the image is pulled automatically):
  ```shell
  ./gradlew test -DintegrationTests=include
  ```
  They create indices, run a set → get round trip over the address-book model
  (covering geo-point, passwords, blob, association, enumeration, and timestamp
  fields), and delete the indices afterwards.
