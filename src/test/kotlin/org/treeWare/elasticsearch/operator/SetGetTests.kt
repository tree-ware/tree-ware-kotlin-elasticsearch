package org.treeWare.elasticsearch.operator

import co.elastic.clients.elasticsearch.ElasticsearchClient
import org.treeWare.elasticsearch.testutil.InMemoryElasticsearchTransport
import org.treeWare.elasticsearch.testutil.assertFullRoundTrip
import org.treeWare.elasticsearch.testutil.decodeSetModel
import org.treeWare.elasticsearch.testutil.delegateRegistries
import org.treeWare.metaModel.addressBookMetaModel
import org.treeWare.metaModel.addressBookRootEntityMeta
import org.treeWare.model.core.MutableEntityModel
import org.treeWare.model.operator.EntityDelegateRegistry
import org.treeWare.model.operator.ErrorCode
import org.treeWare.model.operator.GetEntityDelegate
import org.treeWare.model.operator.GetOperatorId
import org.treeWare.model.operator.Response
import org.treeWare.model.operator.SetEntityDelegate
import org.treeWare.model.operator.SetOperatorId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class SetGetTests {
    private val registries = delegateRegistries()
    private val setDelegates: EntityDelegateRegistry<SetEntityDelegate>? =
        registries.get(SetOperatorId)
    private val getDelegates: EntityDelegateRegistry<GetEntityDelegate>? =
        registries.get(GetOperatorId)

    @Test
    fun `updates and deletes of missing documents report 404 client errors`() {
        val transport = InMemoryElasticsearchTransport()
        val model = decodeSetModel("es_set_mixed.json")

        val response = set(model, ElasticsearchClient(transport))

        // Lois's delete, the root update and Clark's update all target documents
        // absent from the empty store; only Diana's create succeeds.
        val errorList = assertIs<Response.ErrorList>(response)
        assertEquals(ErrorCode.CLIENT_ERROR, errorList.errorCode)
        assertEquals(
            setOf("/persons/a8aacf55-7810-4b43-afe5-4344f25435fd", "/", "/persons/cc477201-48ec-4367-83a4-7fdbd92f8a6f"),
            errorList.errorList.map { it.path }.toSet()
        )
        assertEquals(1, transport.documents.size)
    }

    @Test
    fun `set then get round-trips the create fixture end to end`() {
        val transport = InMemoryElasticsearchTransport()
        val client = ElasticsearchClient(transport)

        createIndices(client, addressBookMetaModel, mappingEntityDelegates = registries.get(CreateIndexRequestsOperatorId))
        assertEquals(createIndexRequests(addressBookMetaModel).size, transport.indices.size)

        val setModel = decodeSetModel("es_set_create.json")
        assertEquals(Response.Success, set(client = client, model = setModel, setEntityDelegates = setDelegates))

        val responseModel = MutableEntityModel(addressBookRootEntityMeta, null)
        assertEquals(Response.Success, get("*:*", client, responseModel, getEntityDelegates = getDelegates))
        assertFullRoundTrip(setModel, responseModel)
    }
}
