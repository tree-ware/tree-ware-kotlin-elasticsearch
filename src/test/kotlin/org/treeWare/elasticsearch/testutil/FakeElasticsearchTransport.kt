package org.treeWare.elasticsearch.testutil

import co.elastic.clients.elasticsearch.core.BulkRequest
import co.elastic.clients.elasticsearch.core.BulkResponse
import co.elastic.clients.elasticsearch.core.DeleteByQueryRequest
import co.elastic.clients.elasticsearch.core.DeleteByQueryResponse
import co.elastic.clients.elasticsearch.core.SearchRequest
import co.elastic.clients.elasticsearch.core.SearchResponse
import co.elastic.clients.elasticsearch.core.search.Hit
import co.elastic.clients.elasticsearch.core.search.TotalHitsRelation
import co.elastic.clients.elasticsearch.indices.CreateIndexRequest
import co.elastic.clients.elasticsearch.indices.CreateIndexResponse
import co.elastic.clients.json.JsonData
import co.elastic.clients.json.JsonpMapper
import co.elastic.clients.json.SimpleJsonpMapper
import co.elastic.clients.transport.ElasticsearchTransport
import co.elastic.clients.transport.Endpoint
import co.elastic.clients.transport.TransportOptions
import java.util.concurrent.CompletableFuture
import java.util.function.Function

/**
 * In-memory fake of [co.elastic.clients.transport.ElasticsearchTransport] for unit tests.
 *
 * Records every request passed to [performRequest] in [requests] and answers:
 * - create-index requests with an acknowledged [co.elastic.clients.elasticsearch.indices.CreateIndexResponse].
 * - bulk requests with [bulkHandler] when set, else with a success response
 * (one `200` item per operation, mirroring its type, index and id).
 * - search requests with [searchHandler] when set, else with an empty-hits response.
 * - delete-by-query requests with a success response deleting nothing.
 * Requests of any other type get a best-effort answer: only the above responses
 * are supported, anything else throws [UnsupportedOperationException].
 *
 * Build a client over it with `ElasticsearchClient(fakeTransport)`.
 *
 * @param failure When non-null, [performRequest] throws it instead of recording
 * and answering. Used to test request-level error mapping.
 * @param bulkHandler Answers bulk requests. Used to simulate per-item failures.
 * @param searchHandler Answers search requests. Used to supply canned search hits.
 */
class FakeElasticsearchTransport(
    var failure: Exception? = null,
    var bulkHandler: ((BulkRequest) -> BulkResponse)? = null,
    var searchHandler: ((SearchRequest) -> SearchResponse<JsonData>)? = null
) : ElasticsearchTransport {
    val requests = mutableListOf<Any?>()

    override fun <RequestT, ResponseT, ErrorT> performRequest(
        request: RequestT,
        endpoint: Endpoint<RequestT, ResponseT, ErrorT>,
        options: TransportOptions?
    ): ResponseT {
        failure?.let { throw it }
        requests.add(request)
        if (request is CreateIndexRequest) {
            @Suppress("UNCHECKED_CAST")
            return CreateIndexResponse.of {
                it.index(request.index()).acknowledged(true).shardsAcknowledged(true)
            } as ResponseT
        }
        if (request is BulkRequest) {
            @Suppress("UNCHECKED_CAST")
            return (bulkHandler?.invoke(request) ?: bulkSuccessResponse(request)) as ResponseT
        }
        if (request is SearchRequest) {
            @Suppress("UNCHECKED_CAST")
            return (searchHandler?.invoke(request) ?: emptySearchResponse()) as ResponseT
        }
        if (request is DeleteByQueryRequest) {
            @Suppress("UNCHECKED_CAST")
            return emptyDeleteByQueryResponse() as ResponseT
        }
        throw UnsupportedOperationException(
            "FakeElasticsearchTransport supports only CreateIndexRequest, BulkRequest, SearchRequest and DeleteByQueryRequest, got: $request"
        )
    }

    override fun <RequestT, ResponseT, ErrorT> performRequestAsync(
        request: RequestT,
        endpoint: Endpoint<RequestT, ResponseT, ErrorT>,
        options: TransportOptions?
    ): CompletableFuture<ResponseT> {
        return try {
            CompletableFuture.completedFuture(performRequest(request, endpoint, options))
        } catch (e: Exception) {
            CompletableFuture.failedFuture(e)
        }
    }

    override fun jsonpMapper(): JsonpMapper = SimpleJsonpMapper()

    override fun options(): TransportOptions = object : TransportOptions {
        override fun headers(): Collection<Map.Entry<String, String>> = emptyList()
        override fun queryParameters(): Map<String, String> = emptyMap()
        override fun onWarnings(): Function<List<String>, Boolean>? = null
        override fun updateToken(token: String?) {}
        override fun keepResponseBodyOnException(): Boolean = false
        override fun toBuilder(): TransportOptions.Builder = throw UnsupportedOperationException()
    }

    override fun close() {}
}

/** A search response with no hits (the default answer for search requests). */
internal fun emptySearchResponse(): SearchResponse<JsonData> = searchResponse(emptyList())

/** A delete-by-query response deleting nothing (the default answer for delete-by-query requests). */
internal fun emptyDeleteByQueryResponse(): DeleteByQueryResponse = DeleteByQueryResponse.of { builder ->
    builder.took(1L).timedOut(false)
    builder.total(0L).deleted(0L)
    builder.batches(0L).versionConflicts(0L).noops(0L)
    builder.retries { it.bulk(0L).search(0L) }
    builder.throttledMillis(0L).requestsPerSecond(-1.0F).throttledUntilMillis(0L)
    builder.failures(emptyList())
    builder
}

/** A search response with the given hits (shards report full success). */
internal fun searchResponse(hits: List<Hit<JsonData>>): SearchResponse<JsonData> =
    SearchResponse.of { builder ->
        builder.took(1L).timedOut(false)
        builder.shards { shards ->
            shards.total(1).successful(1).failed(0)
            shards
        }
        builder.hits { hitsMetadata ->
            hitsMetadata.total { total ->
                total.value(hits.size.toLong()).relation(TotalHitsRelation.Eq)
                total
            }
            hitsMetadata.hits(hits)
            hitsMetadata
        }
        builder
    }
