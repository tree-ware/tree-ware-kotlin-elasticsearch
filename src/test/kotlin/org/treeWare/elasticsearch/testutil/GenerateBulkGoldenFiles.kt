package org.treeWare.elasticsearch.testutil

import co.elastic.clients.elasticsearch.ElasticsearchClient
import co.elastic.clients.elasticsearch.core.BulkRequest
import org.treeWare.elasticsearch.operator.set
import org.treeWare.metaModel.addressBookRootEntityMeta
import org.treeWare.model.core.MutableEntityModel
import org.treeWare.model.decodeJsonFileIntoEntity
import org.treeWare.model.decoder.stateMachine.MultiAuxDecodingStateMachineFactory
import org.treeWare.model.operator.Response
import org.treeWare.model.operator.set.aux.SET_AUX_NAME
import org.treeWare.model.operator.set.aux.SetAuxStateMachine
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Ignore
import kotlin.test.Test

class GenerateBulkGoldenFiles {
    @Ignore
    @Test
    fun `Generate golden JSON files for bulk requests`() {
        val auxDecodingFactory = MultiAuxDecodingStateMachineFactory(SET_AUX_NAME to { SetAuxStateMachine(it) })
        val base: Path = Path.of("src/test/resources/elasticsearch/bulk")
        Files.createDirectories(base)
        listOf("es_set_mixed.json").forEach { inputFile ->
            val model = MutableEntityModel(addressBookRootEntityMeta, null)
            decodeJsonFileIntoEntity(
                "model/$inputFile",
                multiAuxDecodingStateMachineFactory = auxDecodingFactory,
                entity = model
            )
            val transport = FakeElasticsearchTransport()
            val response = set(model, ElasticsearchClient(transport))
            check(response == Response.Success) { "Unexpected set response: $response" }
            val bulkRequest = transport.requests.single() as BulkRequest
            Files.writeString(base.resolve(inputFile.replace(".json", "_bulk.json")), toNormalizedJson(bulkRequest))
        }
        // This is a generator test; it will always pass. Manually inspect/commit generated files.
        assert(true)
    }
}
