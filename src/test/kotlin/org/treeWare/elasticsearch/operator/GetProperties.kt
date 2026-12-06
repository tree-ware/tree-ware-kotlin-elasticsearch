package org.treeWare.elasticsearch.operator

import co.elastic.clients.elasticsearch.ElasticsearchClient
import co.elastic.clients.elasticsearch.core.SearchRequest
import co.elastic.clients.elasticsearch.core.search.Hit
import co.elastic.clients.json.JsonData
import io.kotest.property.Arb
import io.kotest.property.arbitrary.arbitrary
import io.kotest.property.checkAll
import kotlinx.coroutines.test.runTest
import org.treeWare.elasticsearch.index.ENTITY_PATH_FIELD_NAME
import org.treeWare.elasticsearch.testutil.FakeElasticsearchTransport
import org.treeWare.elasticsearch.testutil.elasticsearchException
import org.treeWare.elasticsearch.testutil.randomUuid
import org.treeWare.elasticsearch.testutil.searchHit
import org.treeWare.elasticsearch.testutil.searchResponse
import org.treeWare.elasticsearch.testutil.seeds
import org.treeWare.metaModel.addressBookRootEntityMeta
import org.treeWare.model.core.MutableEntityModel
import org.treeWare.model.core.PrimitiveModel
import org.treeWare.model.core.SetFieldModel
import org.treeWare.model.core.SingleFieldModel
import org.treeWare.model.core.forEachEntity
import org.treeWare.model.core.getCollectionField
import org.treeWare.model.operator.ErrorCode
import org.treeWare.model.operator.Response
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

private const val PERSON_INDEX = "org.tree_ware.test.address_book.main__address_book_person"
private const val ROOT_INDEX = "org.tree_ware.test.address_book.main__address_book_root"

/** Random search strings, including query-syntax characters, blanks and unicode. */
private fun searchStrings(): Arb<String> = arbitrary { rs ->
    val random = rs.random
    val alphabet = ('a'..'z') + ('A'..'Z') + ('0'..'9') + listOf(' ', '*', ':', '@', '.', '-', '_', 'é', '?' as Char)
    List(random.nextInt(0, 24)) { alphabet.random(random) }.joinToString("")
}

/** A valid person hit decodable without delegates (primitives only). */
private fun validPersonHit(random: kotlin.random.Random, tag: Int): Hit<JsonData> {
    val id = randomUuid(random)
    return searchHit(
        PERSON_INDEX, "person-$tag", mapOf(
            ENTITY_PATH_FIELD_NAME to "/persons/$id",
            "id" to id,
            "first_name" to "First$tag",
            "last_name" to "Last$tag"
        )
    )
}

/**
 * Random hit lists mixing [validCount] valid person hits with [invalidCount]
 * broken hits (missing/blank `entity_path_`, undecodable values, unknown fields).
 * Returns the hits plus the ids of the broken ones.
 */
private fun mixedHits(random: kotlin.random.Random, validCount: Int, invalidCount: Int): Pair<List<Hit<JsonData>>, List<String>> {
    val hits = mutableListOf<Hit<JsonData>>()
    val brokenIds = mutableListOf<String>()
    repeat(validCount) { hits.add(validPersonHit(random, it)) }
    repeat(invalidCount) { i ->
        val id = "broken-$i"
        brokenIds.add(id)
        hits.add(
            when (random.nextInt(0, 4)) {
                0 -> searchHit(PERSON_INDEX, id, mapOf("first_name" to "Orphan"))
                1 -> searchHit(PERSON_INDEX, id, mapOf(ENTITY_PATH_FIELD_NAME to "", "first_name" to "Blank"))
                2 -> searchHit(
                    PERSON_INDEX, id, mapOf(
                        ENTITY_PATH_FIELD_NAME to "/persons/${randomUuid(random)}",
                        "is_hero" to "not-a-boolean"
                    )
                )
                else -> searchHit(
                    PERSON_INDEX, id, mapOf(
                        ENTITY_PATH_FIELD_NAME to "/persons/${randomUuid(random)}",
                        "bogus_field" to 1
                    )
                )
            }
        )
    }
    hits.shuffle(random)
    return hits to brokenIds
}

class GetProperties {
    @Test
    fun `search issues _all query_string requests and empty hits stay untouched`() = runTest {
        checkAll(iterations = 50, searchStrings()) { searchString ->
            val transport = FakeElasticsearchTransport()
            val responseModel = MutableEntityModel(addressBookRootEntityMeta, null)
            val response = get(searchString, ElasticsearchClient(transport), responseModel)

            assertEquals(Response.Success, response)
            assertTrue(responseModel.fields.isEmpty())
            val searchRequest = assertIs<SearchRequest>(transport.requests.single())
            assertEquals(listOf("_all"), searchRequest.index())
            assertEquals(searchString, searchRequest.q())
            assertEquals(1000, searchRequest.size())
        }
    }

    @Test
    fun `valid hits apply while broken hits report client errors`() = runTest {
        checkAll(
            iterations = 50,
            arbitrary { rs -> rs.random.nextInt(0, 6) },
            arbitrary { rs -> rs.random.nextInt(0, 5) },
            seeds()
        ) { validCount, invalidCount, seed ->
            val (hits, brokenIds) = mixedHits(kotlin.random.Random(seed), validCount, invalidCount)
            val transport = FakeElasticsearchTransport()
            transport.searchHandler = { searchResponse(hits) }
            val responseModel = MutableEntityModel(addressBookRootEntityMeta, null)
            val response = get("test", ElasticsearchClient(transport), responseModel)

            if (invalidCount == 0) assertEquals(Response.Success, response)
            else {
                val errorList = assertIs<Response.ErrorList>(response)
                assertEquals(ErrorCode.CLIENT_ERROR, errorList.errorCode)
                assertEquals(invalidCount, errorList.errorList.size)
                assertEquals(brokenIds.sorted(), errorList.errorList.map { it.path }.sorted())
            }
            // Broken hits may leave entity shells behind, so valid hits are
            // checked by value (superset) rather than by exact set size.
            if (validCount > 0) {
                val names = mutableSetOf<String>()
                forEachEntity(getCollectionField(responseModel, "persons") as SetFieldModel) { entity ->
                    val field = entity.getField("first_name") as? SingleFieldModel
                    val value = (field?.value as? PrimitiveModel)?.value as? String
                    if (value != null) names.add(value)
                }
                (0 until validCount).forEach { assertTrue(names.contains("First$it"), "Missing First$it in $names") }
            }
        }
    }

    @Test
    fun `repeated hits for one entity merge without duplication`() = runTest {
        checkAll(iterations = 30, searchStrings()) { firstName ->
            val id = "cc477201-48ec-4367-83a4-7fdbd92f8a6f"
            val path = "/persons/$id"
            val transport = FakeElasticsearchTransport()
            transport.searchHandler = {
                searchResponse(
                    listOf(
                        searchHit(
                            PERSON_INDEX, "hit-1", mapOf(
                                ENTITY_PATH_FIELD_NAME to path, "id" to id, "first_name" to firstName
                            )
                        ),
                        searchHit(
                            PERSON_INDEX, "hit-2", mapOf(
                                ENTITY_PATH_FIELD_NAME to path, "id" to id, "last_name" to "Kent"
                            )
                        )
                    )
                )
            }
            val responseModel = MutableEntityModel(addressBookRootEntityMeta, null)
            assertEquals(
                org.treeWare.model.operator.Response.Success,
                get("test", ElasticsearchClient(transport), responseModel)
            )
            val persons = assertIs<SetFieldModel>(responseModel.getField("persons"))
            assertEquals(1, persons.values.size)
        }
    }

    @Test
    fun `request-level failures map by status`() = runTest {
        checkAll(iterations = 50, arbitrary { rs -> rs.random.nextInt(100, 600) }) { status ->
            val failure = if (status % 2 == 0) IOException("connection refused")
            else elasticsearchException(status, "failed to parse query")
            val transport = FakeElasticsearchTransport(failure = failure)
            val response = get(
                "test", ElasticsearchClient(transport), MutableEntityModel(addressBookRootEntityMeta, null)
            )

            val errorList = assertIs<Response.ErrorList>(response)
            val expectedCode = when (failure) {
                is IOException -> ErrorCode.SERVER_ERROR
                else -> if (status in 400..499) ErrorCode.CLIENT_ERROR
                else ErrorCode.SERVER_ERROR
            }
            assertEquals(expectedCode, errorList.errorCode)
            assertEquals(listOf(""), errorList.errorList.map { it.path })
            assertEquals(emptyList(), transport.requests)
        }
    }
}
