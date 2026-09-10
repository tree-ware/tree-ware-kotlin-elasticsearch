package org.treeWare.elasticsearch.operator

import co.elastic.clients.elasticsearch.ElasticsearchClient
import co.elastic.clients.elasticsearch._types.ElasticsearchException
import org.junit.jupiter.api.Tag
import org.treeWare.elasticsearch.operator.delegate.registerElasticsearchOperatorEntityDelegates
import org.treeWare.elasticsearch.test.ElasticsearchTestContainer
import org.treeWare.metaModel.addressBookMetaModel
import org.treeWare.metaModel.addressBookRootEntityFactory
import org.treeWare.metaModel.addressBookRootEntityMeta
import org.treeWare.model.assertMatchesJson
import org.treeWare.model.core.AssociationModel
import org.treeWare.model.core.EntityModel
import org.treeWare.model.core.MutableEntityModel
import org.treeWare.model.core.Password1wayModel
import org.treeWare.model.core.Password2wayModel
import org.treeWare.model.core.PrimitiveModel
import org.treeWare.model.core.SetFieldModel
import org.treeWare.model.core.SingleFieldModel
import org.treeWare.model.core.forEachEntity
import org.treeWare.model.core.getCollectionField
import org.treeWare.model.core.getSingleEntity
import org.treeWare.model.core.getSingleEnumeration
import org.treeWare.model.core.getSingleString
import org.treeWare.model.decodeJsonFileIntoEntity
import org.treeWare.model.decoder.stateMachine.MultiAuxDecodingStateMachineFactory
import org.treeWare.model.encoder.EncodePasswords
import org.treeWare.model.operator.EntityDelegateRegistry
import org.treeWare.model.operator.GetEntityDelegate
import org.treeWare.model.operator.GetOperatorId
import org.treeWare.model.operator.OperatorEntityDelegateRegistry
import org.treeWare.model.operator.Response
import org.treeWare.model.operator.difference
import org.treeWare.model.operator.SetEntityDelegate
import org.treeWare.model.operator.SetOperatorId
import org.treeWare.model.operator.set.aux.SET_AUX_NAME
import org.treeWare.model.operator.set.aux.SetAuxStateMachine
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

private const val CLARK_ID = "cc477201-48ec-4367-83a4-7fdbd92f8a6f"
private const val LOIS_ID = "a8aacf55-7810-4b43-afe5-4344f25435fd"
private const val RELATION_ID = "05ade278-4b44-43da-a0cc-14463854e397"

/**
 * Live round-trip tests: create indices → set → get against a single-node
 * Elasticsearch started by testcontainers (mirroring the testcontainers-based
 * MySQL tests in tree-ware-kotlin-mysql).
 *
 * Run with `./gradlew test -DintegrationTests=include` (needs Docker); plain
 * `./gradlew test` excludes these tests. Indices from the address-book
 * meta-model are deleted before (leftover-tolerant) and after (cleanliness)
 * each run.
 */
@Tag("integrationTest")
class IntegrationTests {
    private val operatorRegistry = OperatorEntityDelegateRegistry().apply {
        registerElasticsearchOperatorEntityDelegates(this)
    }
    private val setEntityDelegates: EntityDelegateRegistry<SetEntityDelegate>? =
        operatorRegistry.get(SetOperatorId)
    private val getEntityDelegates: EntityDelegateRegistry<GetEntityDelegate>? =
        operatorRegistry.get(GetOperatorId)

    private val auxDecodingFactory =
        MultiAuxDecodingStateMachineFactory(SET_AUX_NAME to { SetAuxStateMachine(it) })

    @Test
    fun `create indices, set and get round trip`() {
        val client = ElasticsearchTestContainer.newClient()
        val indexNames = createIndexRequests(addressBookMetaModel).map { it.index() }
        try {
            deleteIndices(client, indexNames)
            createIndices(client, addressBookMetaModel, mappingEntityDelegates = mappingDelegates())

            val setModel = decodeSetModel("es_set_create.json")
            val setResponse = set(setModel, client, setEntityDelegates = setEntityDelegates)
            assertEquals(Response.Success, setResponse)
            client.indices().refresh { it.index(indexNames) }

            assertCityRoundTrip(client)
            assertClarkRoundTrip(client)
            assertLoisRoundTrip(client)
            assertRootAndHeroDetailsRoundTrip(client)
            assertRelationRoundTrip(client)
            assertModelRoundTrip(client, setModel)
        } finally {
            deleteIndices(client, indexNames)
        }
    }

    /** City search decodes the full city tree, including the inline geo-point. */
    private fun assertCityRoundTrip(client: ElasticsearchClient) {
        val responseModel = MutableEntityModel(addressBookRootEntityMeta, null)
        assertEquals(
            Response.Success,
            get("Atlantic", client, responseModel, getEntityDelegates = getEntityDelegates)
        )
        assertMatchesJson(responseModel, "model/es_get_response_geo.json", EncodePasswords.ALL)
    }

    /** Clark search covers blob, association, omitted unhashed password, and UUID key. */
    private fun assertClarkRoundTrip(client: ElasticsearchClient) {
        val responseModel = MutableEntityModel(addressBookRootEntityMeta, null)
        assertEquals(
            Response.Success,
            get("Kent", client, responseModel, getEntityDelegates = getEntityDelegates)
        )
        val clark = singleEntity(responseModel, "persons")
        assertEquals(CLARK_ID, getSingleString(clark, "id"))
        assertEquals("Clark", getSingleString(clark, "first_name"))
        assertEquals("Superman", getSingleString(clark, "hero_name"))
        // An unhashed-only password encodes to nothing, so it is not stored at all.
        assertNull(clark.getField("password"))
        assertNull(clark.getField("main_secret"))
        val picture = (clark.getField("picture") as SingleFieldModel).value as PrimitiveModel
        assertEquals("Picture of Clark Kent", String(picture.value as ByteArray, Charsets.UTF_8))
        val group = ((clark.getField("group") as SingleFieldModel).value as AssociationModel).value
        var groupName: String? = null
        forEachEntity(getCollectionField(group, "groups") as SetFieldModel) { entity ->
            groupName = getSingleString(entity, "name")
        }
        assertEquals("DC", groupName)
    }

    /** Lois search covers hashed-password and encrypted-secret round trips. */
    private fun assertLoisRoundTrip(client: ElasticsearchClient) {
        val responseModel = MutableEntityModel(addressBookRootEntityMeta, null)
        assertEquals(
            Response.Success,
            get("Lane", client, responseModel, getEntityDelegates = getEntityDelegates)
        )
        val lois = singleEntity(responseModel, "persons")
        assertEquals(LOIS_ID, getSingleString(lois, "id"))
        val password = ((lois.getField("password") as SingleFieldModel).value as Password1wayModel)
        assertEquals("test-hashed-lois", password.hashed)
        assertEquals(1, password.hashVersion)
        val secret = ((lois.getField("main_secret") as SingleFieldModel).value as Password2wayModel)
        assertEquals("test-encrypted-main-secret", secret.encrypted)
        assertEquals(1, secret.cipherVersion)
    }

    /** Root search covers singleton settings, timestamp, and a nested single composition. */
    private fun assertRootAndHeroDetailsRoundTrip(client: ElasticsearchClient) {
        val responseModel = MutableEntityModel(addressBookRootEntityMeta, null)
        assertEquals(
            Response.Success,
            get("Super", client, responseModel, getEntityDelegates = getEntityDelegates)
        )
        assertEquals("Super Heroes", getSingleString(responseModel, "name"))
        val lastUpdated = (responseModel.getField("last_updated") as SingleFieldModel).value as PrimitiveModel
        assertEquals(1650390777000UL, lastUpdated.value)
        val clark = singleEntity(responseModel, "persons")
        assertEquals(CLARK_ID, getSingleString(clark, "id"))
        val heroDetails = getSingleEntity(clark, "hero_details")
        assertEquals("Super strength, flight", getSingleString(heroDetails, "strengths"))
        assertEquals("Kryptonite", getSingleString(heroDetails, "weaknesses"))
    }

    /** Relation search covers enumeration and association-target round trips. */
    private fun assertRelationRoundTrip(client: ElasticsearchClient) {
        val responseModel = MutableEntityModel(addressBookRootEntityMeta, null)
        assertEquals(
            Response.Success,
            get("colleague", client, responseModel, getEntityDelegates = getEntityDelegates)
        )
        val clark = singleEntity(responseModel, "persons")
        val relation = singleEntity(clark, "relations")
        assertEquals(RELATION_ID, getSingleString(relation, "id"))
        assertEquals("colleague", getSingleEnumeration(relation, "relationship"))
        val target = ((relation.getField("person") as SingleFieldModel).value as AssociationModel).value
        val targetId = StringBuilder()
        forEachEntity(getCollectionField(target, "persons") as SetFieldModel) { entity ->
            targetId.append(getSingleString(entity, "id"))
        }
        assertEquals(LOIS_ID, targetId.toString())
    }

    /**
     * Full-tree round trip: a match-all search must reproduce the set model.
     * Compared with the core `difference()` operator instead of JSON
     * round-tripping. The only accepted loss is secrets that are never
     * stored: Clark's unhashed-only password and unencrypted-only main
     * secret are omitted from his document, so they appear in the
     * difference delete-model and nowhere else.
     */
    private fun assertModelRoundTrip(client: ElasticsearchClient, setModel: EntityModel) {
        val responseModel = MutableEntityModel(addressBookRootEntityMeta, null)
        assertEquals(
            Response.Success,
            get("*:*", client, responseModel, getEntityDelegates = getEntityDelegates)
        )
        val diff = difference(setModel, responseModel, ::addressBookRootEntityFactory)
        assertTrue(diff.createModel.isEmpty(), "Unexpected created fields in full-tree round trip")
        assertTrue(diff.updateModel.isEmpty(), "Unexpected updated fields in full-tree round trip")
        assertDeleteModelHasOnlyUnstoredSecrets(diff.deleteModel)
    }

    /** Asserts the difference delete-model holds exactly Clark's never-stored secrets. */
    private fun assertDeleteModelHasOnlyUnstoredSecrets(deleteModel: EntityModel) {
        assertEquals(setOf("persons"), deleteModel.fields.keys, "Unexpected deleted top-level fields")
        assertEquals(1, getCollectionField(deleteModel, "persons").values.size, "Expected exactly 1 deleted person")
        val deletedClark = singleEntity(deleteModel, "persons")
        assertEquals(CLARK_ID, getSingleString(deletedClark, "id"))
        assertEquals(
            setOf("id", "password", "main_secret"),
            deletedClark.fields.keys,
            "Unexpected deleted person fields"
        )
        val password = (deletedClark.getField("password") as SingleFieldModel).value as Password1wayModel
        assertEquals("kryptonite", password.unhashed)
        val secret = (deletedClark.getField("main_secret") as SingleFieldModel).value as Password2wayModel
        assertEquals("Alien from Krypton", secret.unencrypted)
    }

    private fun decodeSetModel(inputFile: String): EntityModel {
        val model = MutableEntityModel(addressBookRootEntityMeta, null)
        decodeJsonFileIntoEntity(
            "model/$inputFile",
            multiAuxDecodingStateMachineFactory = auxDecodingFactory,
            entity = model
        )
        return model
    }

    private fun mappingDelegates() = operatorRegistry.get(CreateIndexRequestsOperatorId)

    /** Returns the single entity of a collection field, failing when it is missing. */
    private fun singleEntity(parent: EntityModel, fieldName: String): EntityModel =
        assertNotNull(
            getCollectionField(parent, fieldName).firstValue() as? EntityModel,
            "Missing $fieldName entity"
        )
}

/** Deletes the given indices, ignoring missing ones so reruns start clean. */
private fun deleteIndices(client: ElasticsearchClient, indexNames: List<String>) {
    try {
        client.indices().delete { it.index(indexNames) }
    } catch (e: ElasticsearchException) {
        if (e.status() != 404) throw e
    }
}
