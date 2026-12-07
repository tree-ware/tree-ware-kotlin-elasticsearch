package org.treeWare.elasticsearch.testutil

import co.elastic.clients.elasticsearch.ElasticsearchClient
import co.elastic.clients.elasticsearch._types.ElasticsearchException
import co.elastic.clients.elasticsearch._types.ErrorResponse
import io.kotest.property.Arb
import io.kotest.property.arbitrary.arbitrary
import org.treeWare.elasticsearch.operator.CreateIndexRequestsOperatorId
import org.treeWare.elasticsearch.operator.delegate.ElasticsearchMappingEntityDelegate
import org.treeWare.elasticsearch.operator.delegate.registerElasticsearchOperatorEntityDelegates
import org.treeWare.metaModel.FieldType
import org.treeWare.metaModel.addressBookRootEntityFactory
import org.treeWare.metaModel.addressBookRootEntityMeta
import org.treeWare.metaModel.getResolvedRootMeta
import org.treeWare.metaModel.newAddressBookMetaModel
import org.treeWare.model.TestCipherV1
import org.treeWare.model.TestHasherV1
import org.treeWare.model.core.EntityModel
import org.treeWare.model.core.MutableEntityModel
import org.treeWare.model.core.MutableFieldModel
import org.treeWare.model.core.MutableSetFieldModel
import org.treeWare.model.core.Password1wayModel
import org.treeWare.model.core.Password2wayModel
import org.treeWare.model.core.PrimitiveModel
import org.treeWare.model.core.SetFieldModel
import org.treeWare.model.core.SingleFieldModel
import org.treeWare.model.core.forEachEntity
import org.treeWare.model.core.getFieldType
import org.treeWare.model.core.isKeyField
import org.treeWare.model.decodeJsonFileIntoEntity
import org.treeWare.model.decoder.stateMachine.MultiAuxDecodingStateMachineFactory
import org.treeWare.model.operator.EntityDelegateRegistry
import org.treeWare.model.operator.OperatorEntityDelegateRegistry
import org.treeWare.model.operator.difference
import org.treeWare.model.operator.set.aux.SET_AUX_NAME
import org.treeWare.model.operator.set.aux.SetAuxStateMachine
import org.treeWare.model.random.ModelTreeConfig
import org.treeWare.model.random.modelTree
import kotlin.test.assertTrue
import kotlin.test.fail
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import kotlin.random.Random

private val auxDecodingFactory =
    MultiAuxDecodingStateMachineFactory(SET_AUX_NAME to { SetAuxStateMachine(it) })

/** Registry with the Elasticsearch operator entity delegates (e.g. geo-point) registered. */
internal fun delegateRegistries(): OperatorEntityDelegateRegistry {
    val registry = OperatorEntityDelegateRegistry()
    registerElasticsearchOperatorEntityDelegates(registry)
    return registry
}

/** Mapping delegates for index creation (null when callers want the delegate-free mapping). */
internal fun mappingDelegates(
    registries: OperatorEntityDelegateRegistry
): EntityDelegateRegistry<ElasticsearchMappingEntityDelegate>? =
    registries.get(CreateIndexRequestsOperatorId)

/** Deletes the given indices, ignoring missing ones so reruns start clean. */
internal fun deleteIndices(client: ElasticsearchClient, indexNames: List<String>) {
    try {
        client.indices().delete { it.index(indexNames) }
    } catch (e: ElasticsearchException) {
        if (e.status() != 404) throw e
    }
}

/** Decodes a set-model fixture (with `set` aux values) from `src/test/resources/model/`. */
internal fun decodeSetModel(inputFile: String): EntityModel {
    val model = MutableEntityModel(addressBookRootEntityMeta, null)
    decodeJsonFileIntoEntity(
        "model/$inputFile",
        multiAuxDecodingStateMachineFactory = auxDecodingFactory,
        entity = model
    )
    return model
}

/** Builds an `ElasticsearchException` carrying the given HTTP status and reason. */
internal fun elasticsearchException(status: Int, reason: String, message: String = "simulated failure"): ElasticsearchException {
    val errorResponse = ErrorResponse.of { builder ->
        builder.status(status).error { error -> error.type("simulated").reason(reason) }
        builder
    }
    return ElasticsearchException(message, errorResponse)
}

/** Runs [block] with stdout and stderr captured, returning everything written. */
internal fun captureOutput(block: () -> Unit): String {
    val originalOut = System.out
    val originalErr = System.err
    val buffer = ByteArrayOutputStream()
    val stream = PrintStream(buffer)
    System.setOut(stream)
    System.setErr(stream)
    try {
        block()
    } finally {
        System.setOut(originalOut)
        System.setErr(originalErr)
    }
    return buffer.toString(Charsets.UTF_8)
}

/** Random seeds for generating correlated random values inside one `checkAll` iteration. */
internal fun seeds(): Arb<Long> = arbitrary { rs -> rs.random.nextLong() }

/**
 * Shared config generating random trees with hashed 1-way and encrypted 2-way
 * passwords. Hashed/encrypted values round-trip through Elasticsearch, so the
 * `equals()` operator can assert the full tree as-is (no unstored-secret
 * allowance needed).
 */
internal val hashedConfig = ModelTreeConfig(hasher = TestHasherV1(), cipher = TestCipherV1())

/**
 * Shared root meta backing [hashedAddressBookTrees] and its response models.
 * A singleton (rather than `addressBookTrees(config)` per call, which builds
 * a fresh meta-model each time) so `old`, `new`, the `difference()` output
 * and the `get()` response all share meta identity, which `equals()` requires.
 */
internal val hashedRootMeta =
    newAddressBookMetaModel(hashedConfig.hasher, hashedConfig.cipher).metaModel
        ?.let { getResolvedRootMeta(it) }
        ?: throw IllegalStateException("Meta-model has validation errors")

/** Root factory bound to [hashedRootMeta] (for `difference()` and `get()` responses). */
internal fun hashedRootFactory(parent: MutableFieldModel?) = MutableEntityModel(hashedRootMeta, parent)

/** Random valid trees sharing [hashedRootMeta], with hashed and encrypted passwords. */
internal fun hashedAddressBookTrees(): Arb<MutableEntityModel> = Arb.modelTree(::hashedRootFactory, hashedConfig)

/** Random canonical UUID string. */
internal fun randomUuid(random: Random): String {
    val hex = ('0'..'9') + ('a'..'f')
    fun part(length: Int) = List(length) { hex.random(random) }.joinToString("")
    return "${part(8)}-${part(4)}-4${part(3)}-8${part(3)}-${part(12)}"
}

/** Mutable person entities of a mutable root model, in set order. */
internal fun personEntities(model: MutableEntityModel): List<MutableEntityModel> =
    ((model.getField("persons") as? MutableSetFieldModel)?.values
        ?.filterIsInstance<MutableEntityModel>() ?: emptyList())

/**
 * Asserts an entire tree survived a `set`/`get` round trip: nothing is missing
 * (empty create-model), nothing differs (empty update-model), and the only
 * accepted loss is unstored secrets (password fields without a hashed or
 * encrypted form are never written to Elasticsearch).
 */
internal fun assertFullRoundTrip(tree: EntityModel, responseModel: EntityModel) {
    val diff = difference(tree, responseModel, ::addressBookRootEntityFactory)
    assertTrue(diff.createModel.isEmpty(), "Response is missing fields present in the set-request")
    assertTrue(diff.updateModel.isEmpty(), "Response has values differing from the set-request")
    assertOnlyUnstoredSecrets(diff.deleteModel, "")
}

private fun assertOnlyUnstoredSecrets(entity: EntityModel, path: String) {
    entity.fields.forEach { (name, field) ->
        val fieldPath = "$path/$name"
        // Key fields are structural: the difference operator always copies them
        // into every difference model to identify the entity. A changed key is
        // still caught by the (must-be-empty) update-model assertion.
        if (field is SingleFieldModel && isKeyField(field)) return@forEach
        when (field) {
            is SetFieldModel -> forEachEntity(field) { element ->
                assertOnlyUnstoredSecrets(element as EntityModel, fieldPath)
            }
            is SingleFieldModel -> when (getFieldType(field)) {
                FieldType.PASSWORD1WAY -> {
                    val password = field.value as? Password1wayModel
                    if (password?.hashed != null) fail("Unexpected deleted stored password at $fieldPath")
                }
                FieldType.PASSWORD2WAY -> {
                    val password = field.value as? Password2wayModel
                    if (password?.encrypted != null) fail("Unexpected deleted stored secret at $fieldPath")
                }
                FieldType.COMPOSITION -> {
                    val value = field.value as? EntityModel
                    if (value != null) assertOnlyUnstoredSecrets(value, fieldPath)
                }
                // Valueless fields (e.g. an association with no target) encode to
                // nothing, so their absence in the response loses no data.
                else -> if (field.value != null) fail("Unexpected deleted field at $fieldPath")
            }
            else -> fail("Unexpected deleted field at $fieldPath")
        }
    }
}
