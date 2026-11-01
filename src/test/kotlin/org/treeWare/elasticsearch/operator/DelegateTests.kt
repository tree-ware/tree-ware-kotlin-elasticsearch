package org.treeWare.elasticsearch.operator

import co.elastic.clients.elasticsearch.ElasticsearchClient
import org.treeWare.elasticsearch.document.DocumentOperation
import org.treeWare.elasticsearch.index.ENTITY_PATH_FIELD_NAME
import org.treeWare.elasticsearch.operator.delegate.ElasticsearchGetEntityDelegate
import org.treeWare.elasticsearch.operator.delegate.ElasticsearchMappingEntityDelegate
import org.treeWare.elasticsearch.operator.delegate.ElasticsearchSetEntityDelegate
import org.treeWare.elasticsearch.operator.delegate.registerElasticsearchOperatorEntityDelegates
import org.treeWare.elasticsearch.testutil.FakeElasticsearchTransport
import org.treeWare.elasticsearch.testutil.searchHit
import org.treeWare.elasticsearch.testutil.searchResponse
import org.treeWare.metaModel.addressBookMetaModel
import org.treeWare.metaModel.addressBookRootEntityMeta
import org.treeWare.model.assertMatchesJson
import org.treeWare.model.core.EntityModel
import org.treeWare.model.core.MutableEntityModel
import org.treeWare.model.decodeJsonFileIntoEntity
import org.treeWare.model.decoder.stateMachine.MultiAuxDecodingStateMachineFactory
import org.treeWare.model.encoder.EncodePasswords
import org.treeWare.model.operator.EntityDelegateRegistry
import org.treeWare.model.operator.ErrorCode
import org.treeWare.model.operator.GetEntityDelegate
import org.treeWare.model.operator.GetOperatorId
import org.treeWare.model.operator.OperatorEntityDelegateRegistry
import org.treeWare.model.operator.Response
import org.treeWare.model.operator.SetEntityDelegate
import org.treeWare.model.operator.SetOperatorId
import org.treeWare.model.operator.set.aux.SET_AUX_NAME
import org.treeWare.model.operator.set.aux.SetAuxStateMachine
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

private const val GEO_POINT_ENTITY_NAME = "/org.tree_ware.meta_model.geo/point"
private const val GEO_POINT_INDEX = "org.tree_ware.meta_model.geo__point"
private const val CITY_INFO_INDEX = "org.tree_ware.test.address_book.city__address_book_city_info"
private const val PERSON_INDEX = "org.tree_ware.test.address_book.main__address_book_person"

private const val CITY_PATH = "/cities/New York City/New York/United States of America"

class DelegateTests {
    private val operatorRegistry = OperatorEntityDelegateRegistry().apply {
        registerElasticsearchOperatorEntityDelegates(this)
    }
    private val setEntityDelegates: EntityDelegateRegistry<SetEntityDelegate>? =
        operatorRegistry.get(SetOperatorId)
    private val getEntityDelegates: EntityDelegateRegistry<GetEntityDelegate>? =
        operatorRegistry.get(GetOperatorId)
    private val mappingEntityDelegates: EntityDelegateRegistry<ElasticsearchMappingEntityDelegate>? =
        operatorRegistry.get(CreateIndexRequestsOperatorId)

    private val auxDecodingFactory =
        MultiAuxDecodingStateMachineFactory(SET_AUX_NAME to { SetAuxStateMachine(it) })

    @Test
    fun `registry contains geo-point delegates for mapping, set and get operators`() {
        val setDelegate = assertNotNull(setEntityDelegates?.get(GEO_POINT_ENTITY_NAME))
        assertTrue(setDelegate.isSingleValue())
        assertIs<ElasticsearchSetEntityDelegate>(setDelegate)

        val getDelegate = assertNotNull(getEntityDelegates?.get(GEO_POINT_ENTITY_NAME))
        assertIs<ElasticsearchGetEntityDelegate>(getDelegate)

        val mappingDelegate = assertNotNull(mappingEntityDelegates?.get(GEO_POINT_ENTITY_NAME))
        assertIs<ElasticsearchMappingEntityDelegate>(mappingDelegate)
    }

    @Test
    fun `delegated mapping maps city_center to geo_point`() {
        val indexRequests = createIndexRequests(addressBookMetaModel, mappingEntityDelegates)
        val cityInfoRequest = indexRequests.single { it.index() == CITY_INFO_INDEX }

        val cityCenter = assertNotNull(
            cityInfoRequest.mappings()?.properties()?.get("city_center"),
            "Missing city_center mapping in $CITY_INFO_INDEX"
        )
        assertTrue(cityCenter.isGeoPoint, "city_center must map to geo_point, got: $cityCenter")
    }

    @Test
    fun `default mapping skips city_center composition`() {
        val indexRequests = createIndexRequests(addressBookMetaModel)
        val cityInfoRequest = indexRequests.single { it.index() == CITY_INFO_INDEX }

        assertNull(
            cityInfoRequest.mappings()?.properties()?.get("city_center"),
            "city_center must be skipped without mapping delegates"
        )
    }

    @Test
    fun `set with delegates stores geo-point inline and skips point document`() {
        val operations = createDocumentRequests(decodeSetModel("es_set_create.json"), setEntityDelegates)

        // The point entity is never visited as an entity, so no point document is generated.
        assertTrue(
            operations.none { it.index == GEO_POINT_INDEX },
            "Point must not be stored as its own document when delegates are registered"
        )
        val cityInfo = operations.filterIsInstance<DocumentOperation.Create>()
            .single { it.index == CITY_INFO_INDEX }
        assertEquals(
            mapOf("lat" to 40.7128, "lon" to -74.006),
            cityInfo.source["city_center"],
            "city_center must be stored inline as a geo_point value"
        )
    }

    @Test
    fun `set without delegates still generates a separate point document`() {
        val operations = createDocumentRequests(decodeSetModel("es_set_create.json"))

        val point = operations.filterIsInstance<DocumentOperation.Create>()
            .single { it.index == GEO_POINT_INDEX }
        assertEquals(40.7128, point.source["latitude"])
        assertEquals(-74.006, point.source["longitude"])
    }

    @Test
    fun `composition-key leaves are mapped with fully-qualified names`() {
        val indexRequests = createIndexRequests(addressBookMetaModel)
        val cityInfoRequest = indexRequests.single { it.index() == CITY_INFO_INDEX }
        val properties = assertNotNull(cityInfoRequest.mappings()?.properties())

        listOf("city__name", "city__state", "city__country").forEach { qualifiedName ->
            val property = assertNotNull(
                properties[qualifiedName],
                "Missing $qualifiedName mapping in $CITY_INFO_INDEX"
            )
            assertTrue(property.isText, "$qualifiedName must map to text, got: $property")
        }
        assertNull(properties["city"], "Composition key must not be mapped inline in $CITY_INFO_INDEX")
        assertTrue(
            properties.keys.none { it == "name" || it == "state" || it == "country" },
            "Bare key-leaf names must not be mapped in $CITY_INFO_INDEX: ${properties.keys}"
        )
    }

    @Test
    fun `set stores composition-key leaves under fully-qualified names`() {
        val operations = createDocumentRequests(decodeSetModel("es_set_create.json"))

        val cityInfo = operations.filterIsInstance<DocumentOperation.Create>()
            .single { it.index == CITY_INFO_INDEX }
        assertEquals("New York City", cityInfo.source["city__name"])
        assertEquals("New York", cityInfo.source["city__state"])
        assertEquals("United States of America", cityInfo.source["city__country"])
        assertTrue(
            cityInfo.source.keys.none { it == "name" || it == "state" || it == "country" },
            "Bare key-leaf names must not collide with sibling fields: ${cityInfo.source.keys}"
        )
    }

    @Test
    fun `get with delegates decodes geo-point into composition`() {
        val transport = FakeElasticsearchTransport()
        transport.searchHandler = {
            searchResponse(
                listOf(
                    searchHit(
                        CITY_INFO_INDEX, CITY_PATH, mapOf(
                            ENTITY_PATH_FIELD_NAME to CITY_PATH,
                            // Composition keys are stored flattened at the top level under
                            // fully-qualified names.
                            "city__name" to "New York City",
                            "city__state" to "New York",
                            "city__country" to "United States of America",
                            "info" to "One of the most populous major cities in USA",
                            "is_coastal_city" to true,
                            "water_body_name" to "Atlantic Ocean",
                            "city_center" to mapOf("lat" to 40.7128, "lon" to -74.006)
                        )
                    )
                )
            )
        }
        val client = ElasticsearchClient(transport)
        val responseModel = MutableEntityModel(addressBookRootEntityMeta, null)

        val response = get("Atlantic", client, responseModel, getEntityDelegates = getEntityDelegates)

        assertEquals(Response.Success, response)
        assertMatchesJson(responseModel, "model/es_get_response_geo.json", EncodePasswords.ALL)
    }

    @Test
    fun `get without delegates reports inline composition value as client error`() {
        val transport = FakeElasticsearchTransport()
        transport.searchHandler = {
            searchResponse(
                listOf(
                    searchHit(
                        CITY_INFO_INDEX, CITY_PATH, mapOf(
                            ENTITY_PATH_FIELD_NAME to CITY_PATH,
                            "city_center" to mapOf("lat" to 40.7128, "lon" to -74.006)
                        )
                    )
                )
            )
        }
        val client = ElasticsearchClient(transport)

        val response = get("Atlantic", client, MutableEntityModel(addressBookRootEntityMeta, null))

        val errorList = assertIs<Response.ErrorList>(response)
        assertEquals(ErrorCode.CLIENT_ERROR, errorList.errorCode)
        assertEquals(1, errorList.errorList.size)
        assertEquals(CITY_PATH, errorList.errorList.single().path)
    }

    @Test
    fun `get reports unqualified composition-key leaf as client error`() {
        // Bare leaf names no longer decode into composition keys: a top-level
        // `name` field in a city_info document matches no sibling field and no
        // qualified key leaf, so it is a client error rather than a silent
        // collision with the `city__name` key leaf.
        val transport = FakeElasticsearchTransport()
        transport.searchHandler = {
            searchResponse(
                listOf(
                    searchHit(
                        CITY_INFO_INDEX, CITY_PATH, mapOf(
                            ENTITY_PATH_FIELD_NAME to CITY_PATH,
                            "name" to "New York City"
                        )
                    )
                )
            )
        }
        val client = ElasticsearchClient(transport)

        val response = get("New York", client, MutableEntityModel(addressBookRootEntityMeta, null))

        val errorList = assertIs<Response.ErrorList>(response)
        assertEquals(ErrorCode.CLIENT_ERROR, errorList.errorCode)
        assertEquals(1, errorList.errorList.size)
        assertEquals(CITY_PATH, errorList.errorList.single().path)
    }

    @Test
    fun `get still reports unknown non-key fields as client error`() {
        val personPath = "/persons/cc477201-48ec-4367-83a4-7fdbd92f8a6f"
        val transport = FakeElasticsearchTransport()
        transport.searchHandler = {
            searchResponse(
                listOf(
                    searchHit(
                        PERSON_INDEX, personPath, mapOf(
                            ENTITY_PATH_FIELD_NAME to personPath,
                            "bogus_field" to 1
                        )
                    )
                )
            )
        }
        val client = ElasticsearchClient(transport)

        val response = get("Clark", client, MutableEntityModel(addressBookRootEntityMeta, null))

        val errorList = assertIs<Response.ErrorList>(response)
        assertEquals(ErrorCode.CLIENT_ERROR, errorList.errorCode)
        assertEquals(1, errorList.errorList.size)
        val error = errorList.errorList.single()
        assertEquals(personPath, error.path)
        assertTrue(error.error.contains("bogus_field"), "Missing field name: ${error.error}")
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
}
