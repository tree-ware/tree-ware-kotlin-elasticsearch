package org.treeWare.elasticsearch.operator

import co.elastic.clients.elasticsearch.ElasticsearchClient
import io.kotest.property.arbitrary.arbitrary
import io.kotest.property.checkAll
import kotlinx.coroutines.test.runTest
import org.treeWare.elasticsearch.testutil.FakeElasticsearchTransport
import org.treeWare.metaModel.addressBookMetaModel
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** Random failure messages (possibly blank). */
private fun failureMessages() = arbitrary { rs ->
    val random = rs.random
    List(random.nextInt(0, 32)) { ('a'..'z').random(random) }.joinToString("")
}

class CreateIndexRequestsProperties {
    @Test
    fun `createIndices issues one request per entity and propagates failures`() = runTest {
        val expectedNames = createIndexRequests(addressBookMetaModel).map { it.index() }

        val transport = FakeElasticsearchTransport()
        createIndices(ElasticsearchClient(transport), addressBookMetaModel)
        val actualNames = transport.requests.map {
            (it as co.elastic.clients.elasticsearch.indices.CreateIndexRequest).index()
        }
        assertEquals(expectedNames.size, actualNames.size)
        assertEquals(expectedNames.sorted(), actualNames.sorted())

        checkAll(iterations = 20, failureMessages()) { message ->
            val failing = FakeElasticsearchTransport(failure = IOException(message.ifBlank { "refused" }))
            assertFailsWith<IOException> {
                createIndices(ElasticsearchClient(failing), addressBookMetaModel)
            }
            assertEquals(emptyList(), failing.requests)
        }
    }
}
