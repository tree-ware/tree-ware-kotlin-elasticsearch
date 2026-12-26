package org.treeWare.elasticsearch.operator.delegate

import com.fasterxml.jackson.databind.ObjectMapper
import okio.Buffer
import org.treeWare.elasticsearch.document.DroppedSet
import org.treeWare.elasticsearch.index.ENTITY_PATH_FIELD_NAME
import org.treeWare.elasticsearch.index.getIndexName
import org.treeWare.elasticsearch.util.getFieldDocumentName
import org.treeWare.elasticsearch.document.DocumentOperation
import org.treeWare.metaModel.FieldType
import org.treeWare.metaModel.getFieldTypeMeta
import org.treeWare.metaModel.getFieldsMeta
import org.treeWare.metaModel.isCompositionFieldMeta
import org.treeWare.metaModel.isKeyFieldMeta
import org.treeWare.model.core.AssociationModel
import org.treeWare.model.core.ElementModel
import org.treeWare.model.core.EntityModel
import org.treeWare.model.core.EnumerationModel
import org.treeWare.model.core.FieldModel
import org.treeWare.model.core.Keys
import org.treeWare.model.core.PrimitiveModel
import org.treeWare.model.core.SetFieldModel
import org.treeWare.model.core.SingleFieldModel
import org.treeWare.model.core.getFieldName
import org.treeWare.model.core.getFieldType
import org.treeWare.model.core.getMetaModelResolved
import org.treeWare.model.core.isKeyField
import org.treeWare.model.encoder.EncodePasswords
import org.treeWare.model.encoder.encodeJson
import org.treeWare.model.operator.EntityDelegateRegistry
import org.treeWare.model.operator.Response
import org.treeWare.model.operator.SetEntityDelegate
import org.treeWare.model.operator.set.SetDelegate
import org.treeWare.model.operator.set.aux.SetAux
import org.treeWare.model.operator.set.aux.getSetAux
import org.treeWare.util.encodeBase64

internal class ElasticsearchSetDelegate(
    internal val setEntityDelegates: EntityDelegateRegistry<SetEntityDelegate>? = null
) : SetDelegate {
    // NOTE: the order of operations is important: deletes are issued before
    // creates and updates so that stale documents cannot shadow recreated
    // ones (the Elasticsearch analog of `MySqlSetDelegate` command ordering).
    // Creates and updates keep model-traversal order. Dropped compositions
    // and nested members of whole-deleted entities are collected alongside
    // and removed via delete-by-query after the bulk request.
    val operations: List<DocumentOperation>
        get() = deleteOperations + createUpdateOperations

    /** Dropped compositions (null-marked sets) with no member identity, removed via delete-by-query. */
    val droppedSets = mutableListOf<DroppedSet>()

    private val deleteOperations = mutableListOf<DocumentOperation>()
    private val createUpdateOperations = mutableListOf<DocumentOperation>()

    override fun begin(): Response = Response.Success

    override fun setEntity(
        setAux: SetAux,
        entity: EntityModel,
        fieldPath: String,
        entityPath: String,
        ancestorKeys: List<Keys>,
        keys: List<SingleFieldModel>,
        associations: List<FieldModel>,
        other: List<FieldModel>
    ): Response {
        val entityMeta = entity.meta ?: throw IllegalStateException("Entity at $entityPath does not have meta")
        val index = getIndexName(entityMeta)
        // Use the entity path (with key values): unlike the field path, it
        // uniquely identifies the instance, which the document `_id` requires.
        when (setAux) {
            SetAux.CREATE -> {
                val source = mutableMapOf<String, Any?>()
                source[ENTITY_PATH_FIELD_NAME] = entityPath
                keys.forEach { addField(source, entityPath, it) }
                associations.forEach { addField(source, entityPath, it) }
                other.forEach { addField(source, entityPath, it) }
                createUpdateOperations.add(DocumentOperation.Create(index, entityPath, source))
            }
            // Only the updated fields are sent, and they are merged into the
            // existing document (never replacing it). Keys and the entity path
            // are not part of the update: they address the document via its
            // `_id`, which is immutable. Single-field entity `_id`s carry no
            // key segments (keys are ordinary field values), so key changes
            // update the same document in place. Dropped compositions are
            // removed via delete-by-query (collected below).
            SetAux.UPDATE -> {
                val (updateFields, dropped) = partitionDroppedSets(associations + other)
                collectDroppedSets(dropped, entityPath)
                val partialSource = mutableMapOf<String, Any?>()
                updateFields.forEach { addUpdateField(partialSource, entityPath, it) }
                createUpdateOperations.add(DocumentOperation.Update(index, entityPath, partialSource))
            }
            // A keys-only (or empty) DELETE removes the whole document. Any
            // other DELETE removes only its null-marked fields and
            // DELETE-marked composition children (handled by their own
            // setEntity calls), retaining the document shell (mirroring
            // `InMemorySetDelegate` and `delete()`).
            SetAux.DELETE -> if (isKeysOnly(entity)) {
                deleteOperations.add(DocumentOperation.Delete(index, entityPath))
                // Nested member documents have no identity in this request
                // (e.g. an emptied single composition carries no children),
                // so they are removed via delete-by-query.
                collectNestedDrops(entityMeta, entityPath)
            }
            else {
                val (updateFields, dropped) = partitionDroppedSets(associations + other)
                collectDroppedSets(dropped, entityPath)
                val partialSource = mutableMapOf<String, Any?>()
                updateFields.forEach { addUpdateField(partialSource, entityPath, it) }
                // Deleting a missing entity is a no-op success (mirroring
                // `InMemorySetDelegate`), so a `404` for this update is
                // tolerated. An update with no null markers changes nothing
                // and is skipped.
                if (partialSource.isNotEmpty()) createUpdateOperations.add(
                    DocumentOperation.Update(index, entityPath, partialSource, tolerateMissing = true)
                )
            }
        }
        return Response.Success
    }

    override fun end(): Response = Response.Success
}

/**
 * Returns true if [entity] has no non-key fields (it is empty or carries
 * only keys). Such a DELETE request specifies the entity itself and removes
 * it whole (mirroring `InMemorySetDelegate`).
 */
private fun isKeysOnly(entity: EntityModel): Boolean =
    entity.fields.values.all { isKeyField(it) }

/**
 * Splits [fields] into ordinary update fields and dropped compositions
 * (null-marked composition sets). Dropped compositions have no member
 * identity, so their documents are removed via delete-by-query instead of
 * the bulk update. Everything else — including null-marked association sets
 * — stays with the update fields: associations are values stored in the
 * parent document, so nulling them removes the whole field.
 */
private fun partitionDroppedSets(fields: List<FieldModel>): Pair<List<FieldModel>, List<SetFieldModel>> {
    val updateFields = mutableListOf<FieldModel>()
    val dropped = mutableListOf<SetFieldModel>()
    fields.forEach { field ->
        val setField = field as? SetFieldModel
        if (setField != null && setField.isNull &&
            getFieldTypeMeta(requireNotNull(setField.meta) { "Field meta is missing" }) == FieldType.COMPOSITION
        ) dropped.add(setField)
        else updateFields.add(field)
    }
    return updateFields to dropped
}

/**
 * Collects delete-by-query targets for dropped compositions: every index
 * holding member documents (including nested compositions) with the entity
 * path of the dropped set as the match prefix.
 */
private fun ElasticsearchSetDelegate.collectDroppedSets(dropped: List<SetFieldModel>, parentEntityPath: String) {
    dropped.forEach { setField ->
        val prefix =
            if (parentEntityPath == "/") "/${getFieldName(setField)}"
            else "$parentEntityPath/${getFieldName(setField)}"
        val indices = collectDropIndices(setField.meta)
        if (indices.isNotEmpty()) droppedSets.add(DroppedSet(indices, prefix))
    }
}

/**
 * Collects the indices holding the member documents of the dropped
 * composition [fieldMeta] (the composition itself before nested
 * compositions), skipping entity types stored inline by single-value
 * delegates.
 */
private fun ElasticsearchSetDelegate.collectDropIndices(fieldMeta: EntityModel?): List<String> {
    val targetMeta = getMetaModelResolved(fieldMeta)?.compositionMeta
        ?: throw IllegalStateException("Composition meta-model is not resolved")
    val targetFullName = getMetaModelResolved(targetMeta)?.fullName
    if (targetFullName != null && setEntityDelegates?.get(targetFullName)?.isSingleValue() == true) return emptyList()
    val indices = mutableListOf(getIndexName(targetMeta))
    collectNestedIndicesInto(targetMeta, indices, mutableSetOf(targetFullName ?: getIndexName(targetMeta)))
    return indices
}

/**
 * Collects delete-by-query targets for the nested compositions of a
 * whole-deleted entity: every index holding nested member documents with the
 * entity path as the match prefix. Members with their own DELETE operations
 * are matched redundantly but harmlessly; members with no identity in this
 * request (e.g. children of an emptied single composition) are removed only
 * this way.
 */
private fun ElasticsearchSetDelegate.collectNestedDrops(entityMeta: EntityModel, entityPath: String) {
    val indices = mutableListOf<String>()
    collectNestedIndicesInto(entityMeta, indices, mutableSetOf())
    if (indices.isNotEmpty()) {
        val prefix = if (entityPath == "/") "/" else "$entityPath/"
        droppedSets.add(DroppedSet(indices, prefix))
    }
}

/**
 * Appends the indices of the nested compositions of [entityMeta] (parents
 * before nested compositions), skipping entity types stored inline by
 * single-value delegates.
 */
private fun ElasticsearchSetDelegate.collectNestedIndicesInto(
    entityMeta: EntityModel,
    indices: MutableList<String>,
    visited: MutableSet<String>
) {
    getFieldsMeta(entityMeta).values
        .filter { isCompositionFieldMeta(it as EntityModel) && !isKeyFieldMeta(it as EntityModel) }
        .forEach { fieldMeta ->
            val targetMeta = getMetaModelResolved(fieldMeta as EntityModel)?.compositionMeta
                ?: throw IllegalStateException("Composition meta-model is not resolved")
            val targetFullName = getMetaModelResolved(targetMeta)?.fullName
            if (targetFullName != null && setEntityDelegates?.get(targetFullName)?.isSingleValue() == true) return@forEach
            if (!visited.add(targetFullName ?: getIndexName(targetMeta))) return@forEach
            indices.add(getIndexName(targetMeta))
            collectNestedIndicesInto(targetMeta, indices, visited)
        }
}

private fun ElasticsearchSetDelegate.addField(source: MutableMap<String, Any?>, entityPath: String, field: FieldModel) {
    val singleField = field as? SingleFieldModel
        ?: throw IllegalStateException("Multi-valued field in entity $entityPath is not supported")
    val value = encodeFieldValue(entityPath, singleField) ?: return
    // Composition-key leaves are stored under fully-qualified names (`city__name`) so they
    // cannot collide with sibling field names; all other fields use their plain field name.
    source[getFieldDocumentName(singleField)] = value
}

/**
 * Adds a field to an UPDATE (or field-level DELETE) partial source. Set
 * fields only reach here as null-marked association sets (dropped
 * compositions are removed via delete-by-query instead): nulling the document
 * field removes the whole association. Anything else is delegated to
 * [addFieldForUpdate].
 */
private fun ElasticsearchSetDelegate.addUpdateField(
    source: MutableMap<String, Any?>,
    entityPath: String,
    field: FieldModel
) {
    val setField = field as? SetFieldModel
    if (setField != null) {
        if (setField.isNull) source[getFieldName(setField)] = null
        return
    }
    addFieldForUpdate(source, entityPath, field)
}

/**
 * Adds a field to an UPDATE partial source, preserving deletion markers.
 *
 * `Difference.toSetRequest()` nulls deleted single fields inside UPDATE parents.
 * Core in-memory `set()` detaches those fields; Elasticsearch must remove them
 * from the stored document instead of leaving stale values. Explicit `null`
 * in the partial source merges to `null` in the fake transport (and to a null
 * `_source` value in real Elasticsearch), which `get()` skips, so the response
 * omits the field as `new` does. Valueless-but-present fields (e.g. unhashed
 * passwords encoding to nothing, valueless associations) still encode to null
 * without a null marker and are omitted as in CREATEs.
 *
 * Deleted delegated compositions (e.g. a removed geo-point) arrive as separate
 * DELETE entities, which the traversal aborts (no separate document exists for
 * inline values). Their deletion is expressed here by nulling the inline field
 * in the parent update when the composition value carries a DELETE aux.
 */
private fun ElasticsearchSetDelegate.addFieldForUpdate(
    source: MutableMap<String, Any?>,
    entityPath: String,
    field: FieldModel
) {
    val singleField = field as? SingleFieldModel
        ?: throw IllegalStateException("Multi-valued field in entity $entityPath is not supported")
    if (singleField.value == null) {
        source[getFieldDocumentName(singleField)] = null
        return
    }
    if (getFieldType(singleField) == FieldType.COMPOSITION) {
        val compositionEntity = singleField.value as? EntityModel
        if (compositionEntity != null && getSetAux(compositionEntity) == SetAux.DELETE) {
            source[getFieldDocumentName(singleField)] = null
            return
        }
    }
    val value = encodeFieldValue(entityPath, singleField) ?: return
    source[getFieldDocumentName(singleField)] = value
}

/** Encodes a single field value into a JSON-compatible document value. Returns null for null values. */
private fun ElasticsearchSetDelegate.encodeFieldValue(entityPath: String, field: SingleFieldModel): Any? {
    val fieldValue = field.value ?: return null
    return when (getFieldType(field)) {
        FieldType.BOOLEAN,
        FieldType.INT8,
        FieldType.INT16,
        FieldType.INT32,
        FieldType.INT64,
        FieldType.FLOAT,
        FieldType.DOUBLE,
        FieldType.BIG_INTEGER,
        FieldType.BIG_DECIMAL,
        FieldType.STRING -> (fieldValue as PrimitiveModel).value
        FieldType.UINT8 -> (fieldValue as PrimitiveModel).value.let { (it as UByte).toShort() }
        FieldType.UINT16 -> (fieldValue as PrimitiveModel).value.let { (it as UShort).toInt() }
        FieldType.UINT32 -> (fieldValue as PrimitiveModel).value.let { (it as UInt).toLong() }
        FieldType.UINT64 -> toJsonLong((fieldValue as PrimitiveModel).value as ULong)
        // The mapping uses `date` with `epoch_millis` format, so store epoch milliseconds.
        FieldType.TIMESTAMP -> toJsonLong((fieldValue as PrimitiveModel).value as ULong)
        FieldType.UUID -> (fieldValue as PrimitiveModel).value.toString()
        // The mapping uses `binary`, which expects base-64-encoded strings.
        FieldType.BLOB -> encodeBase64((fieldValue as PrimitiveModel).value as ByteArray)
        // Store the hashed/encrypted form as a nested JSON object.
        FieldType.PASSWORD1WAY,
        FieldType.PASSWORD2WAY -> encodeElementToNestedJson(fieldValue)
        FieldType.ALIAS -> throw IllegalStateException("Alias fields are not supported in entity $entityPath")
        // Store the symbolic name (the mapping is `keyword`).
        FieldType.ENUMERATION -> (fieldValue as EnumerationModel).value
        // Store the association (target keys) as a nested JSON object.
        FieldType.ASSOCIATION -> encodeElementToNestedJson(fieldValue as AssociationModel)
        // Compositions are stored as their own documents, never inline. A composition
        // reaches here only if a single-value entity delegate is registered for it.
        FieldType.COMPOSITION -> encodeDelegatedComposition(entityPath, field)
    }
}

/**
 * Encodes a single-value delegated composition (e.g. geo-point) inline.
 * Returns null when the composition has no value (the caller omits nulls).
 */
private fun ElasticsearchSetDelegate.encodeDelegatedComposition(entityPath: String, field: SingleFieldModel): Any? {
    val compositionMeta = getMetaModelResolved(field.meta)?.compositionMeta
        ?: throw IllegalStateException("Composition ${getFieldName(field)} in entity $entityPath has no target entity")
    val entityFullName = getMetaModelResolved(compositionMeta)?.fullName
    val entityDelegate = entityFullName?.let { setEntityDelegates?.get(it) } as? ElasticsearchSetEntityDelegate
        ?: throw IllegalStateException("Composition fields are not supported in entity $entityPath")
    val compositionEntity = field.value as? EntityModel ?: return null
    return entityDelegate.encodeSingleValue(compositionEntity)
}

private fun toJsonLong(value: ULong): Number =
    if (value <= Long.MAX_VALUE.toULong()) value.toLong() else java.math.BigInteger(value.toString())

private val jsonMapper = ObjectMapper()

/**
 * Encodes a password or association value as a nested JSON object (parsed into
 * maps and lists) for the document `_source`. Returns null when there is
 * nothing to store (a password without a hashed/encrypted form encodes to
 * nothing); the caller omits nulls from the document.
 */
private fun encodeElementToNestedJson(element: ElementModel): Map<String, Any?>? {
    val buffer = Buffer()
    if (!encodeJson(element, buffer, encodePasswords = EncodePasswords.HASHED_AND_ENCRYPTED)) {
        throw IllegalStateException("Unable to encode element to JSON")
    }
    val json = buffer.readUtf8()
    if (json.isBlank()) return null
    @Suppress("UNCHECKED_CAST")
    return jsonMapper.readValue(json, Map::class.java) as Map<String, Any?>
}
