package org.treeWare.elasticsearch.operator

import co.elastic.clients.elasticsearch.ElasticsearchClient
import co.elastic.clients.elasticsearch._types.ElasticsearchException
import co.elastic.clients.elasticsearch.core.SearchRequest
import co.elastic.clients.elasticsearch.core.search.Hit
import co.elastic.clients.json.JsonData
import com.fasterxml.jackson.databind.ObjectMapper
import okio.Buffer
import org.lighthousegames.logging.logging
import org.treeWare.elasticsearch.index.ENTITY_PATH_FIELD_NAME
import org.treeWare.metaModel.FieldType
import org.treeWare.metaModel.getFieldTypeMeta
import org.treeWare.metaModel.getKeyFieldsMeta
import org.treeWare.metaModel.getMetaName
import org.treeWare.model.core.ElementModel
import org.treeWare.model.core.EntityModel
import org.treeWare.model.core.EnumerationModel
import org.treeWare.model.core.FieldModel
import org.treeWare.model.core.MutableEntityModel
import org.treeWare.model.core.MutableEnumerationModel
import org.treeWare.model.core.MutablePrimitiveModel
import org.treeWare.model.core.MutableSetFieldModel
import org.treeWare.model.core.MutableSingleFieldModel
import org.treeWare.model.core.PrimitiveModel
import org.treeWare.model.core.SingleFieldModel
import org.treeWare.model.core.getCompositionEntityMeta
import org.treeWare.model.core.getFieldType
import org.treeWare.model.core.getMetaModelResolved
import org.treeWare.model.decoder.decodeJsonField
import org.treeWare.model.operator.ElementModelError
import org.treeWare.model.operator.ErrorCode
import org.treeWare.model.operator.Response
import org.treeWare.util.decodeBase64
import org.treeWare.util.encodeBase64
import java.io.IOException

private val logger = logging()
private val jsonMapper = ObjectMapper()

/** Maximum number of search hits decoded into the response model per `get()` call. */
private const val SEARCH_RESULT_SIZE = 1000

/**
 * Reads tree-ware entities from Elasticsearch with a plain search string,
 * mirroring MySQL `get` (which populates a response model) but without
 * request-tree/field-projection semantics.
 *
 * Issues a `query_string` search (`q = searchString`) against all indices
 * (`_all`) and decodes every hit's `_source` into [responseModel]: hits are
 * grouped by their [ENTITY_PATH_FIELD_NAME] source field, each hit's entity is
 * located (creating intermediate entities as needed) by navigating that path
 * from the response root, and the remaining source fields are decoded into it.
 * Hits for the same entity merge into one entity instance.
 *
 * - An empty search result returns [Response.Success] with [responseModel] untouched.
 * - Hits without an [ENTITY_PATH_FIELD_NAME] source field and hits with
 * undecodable field values are reported as [Response.ErrorList] with
 * [ErrorCode.CLIENT_ERROR] (one entry per bad hit; valid hits are still applied).
 * - Search-level failures are returned, not thrown: an [ElasticsearchException]
 * maps by its HTTP status (4xx → [ErrorCode.CLIENT_ERROR], 5xx →
 * [ErrorCode.SERVER_ERROR]) and a transport [IOException] maps to
 * [ErrorCode.SERVER_ERROR]. This mirrors `set`'s error mapping.
 *
 * Key segments of single (non-set) compositions in a path are consumed but not
 * validated: field values always come from `_source`. Key segments of set
 * compositions locate (or create) the matching set entity.
 *
 * @param searchString Plain search string (`query_string` syntax) run against all indices.
 * @param client Elasticsearch client used to issue the search request.
 * @param responseModel Response tree populated from the search hits.
 * @param logRequests When true, the search request and hit count are logged.
 */
fun get(
    searchString: String,
    client: ElasticsearchClient,
    responseModel: MutableEntityModel,
    logRequests: Boolean = false
): Response {
    if (logRequests) logger.info { "Search: q=$searchString index=_all" }
    val searchRequest = SearchRequest.of { it.index("_all").q(searchString).size(SEARCH_RESULT_SIZE) }
    val searchResponse = try {
        client.search(searchRequest, JsonData::class.java)
    } catch (e: ElasticsearchException) {
        val status = e.status()
        logger.error { "Search request failed with status $status" }
        val reason = e.error()?.reason()?.takeIf { it.isNotBlank() } ?: "status $status"
        return searchRequestError(status, reason)
    } catch (e: IOException) {
        logger.error { "Exception for search request with q=$searchString" }
        val reason = e.message?.takeIf { it.isNotBlank() } ?: "transport error"
        return searchRequestError(null, reason)
    }
    val hits = searchResponse.hits().hits()
    if (logRequests) logger.info { "Search returned ${hits.size} hits" }
    val errors = mutableListOf<ElementModelError>()
    hits.forEach { hit ->
        try {
            applyHit(responseModel, hit)
        } catch (e: IllegalStateException) {
            errors.add(ElementModelError(hit.id() ?: "", e.message ?: "unable to decode hit"))
        }
    }
    return if (errors.isEmpty()) Response.Success else Response.ErrorList(ErrorCode.CLIENT_ERROR, errors)
}

/**
 * Builds the response for a search-level failure (an [ElasticsearchException]
 * with the given HTTP status, or a transport failure with a null status).
 * The failure is not tied to one entity instance, so the error path is empty.
 */
private fun searchRequestError(status: Int?, reason: String): Response.ErrorList {
    val errorCode = if (status == null || status !in 400..499) ErrorCode.SERVER_ERROR else ErrorCode.CLIENT_ERROR
    return Response.ErrorList(errorCode, listOf(ElementModelError("", "unable to search: $reason")))
}

/** Decodes a single search hit into the response tree. Pure decode (no client interaction). */
internal fun applyHit(responseModel: MutableEntityModel, hit: Hit<JsonData>) {
    val source = hit.source() ?: throw IllegalStateException("Hit ${hit.id()} has no _source")
    val sourceMap = toSourceMap(source, hit.id())
    val entityPath = sourceMap[ENTITY_PATH_FIELD_NAME] as? String
        ?: throw IllegalStateException("Hit is missing $ENTITY_PATH_FIELD_NAME")
    if (entityPath.isBlank()) throw IllegalStateException("Hit has a blank $ENTITY_PATH_FIELD_NAME")
    val target = getOrCreateEntity(responseModel, entityPath)
    sourceMap.forEach { (fieldName, value) ->
        if (fieldName != ENTITY_PATH_FIELD_NAME) setResponseField(target, entityPath, fieldName, value)
    }
}

private fun toSourceMap(source: JsonData, hitId: String?): Map<String, Any?> {
    val json = source.toJson().toString()
    @Suppress("UNCHECKED_CAST")
    return try {
        jsonMapper.readValue(json, Map::class.java) as Map<String, Any?>
    } catch (e: Exception) {
        throw IllegalStateException("Hit $hitId has a _source that is not a JSON object")
    }
}

/**
 * Locates the response entity for an entity path, creating intermediate
 * entities as needed. Path segments alternate between composition field names
 * and key values (one segment per flattened key field); keyless entities
 * contribute no key segments. Escaped (`\/`, `\\`, `\*`) characters in key
 * values are unescaped before matching.
 */
internal fun getOrCreateEntity(root: MutableEntityModel, entityPath: String): MutableEntityModel {
    if (entityPath == "/") return root
    if (!entityPath.startsWith("/")) throw IllegalStateException("Invalid entity path: $entityPath")
    val segments = splitPath(entityPath)
    var current = root
    var index = 0
    while (index < segments.size) {
        val fieldName = segments[index++]
        val field = try {
            current.getOrNewField(fieldName)
        } catch (e: IllegalStateException) {
            throw IllegalStateException("Path $entityPath has unknown field $fieldName")
        }
        if (getFieldType(field) != FieldType.COMPOSITION) {
            throw IllegalStateException("Path $entityPath traverses non-composition field $fieldName")
        }
        val compositionMeta = getCompositionEntityMeta(field)
        val keyNames = flattenedKeyNames(compositionMeta)
        if (index + keyNames.size > segments.size) {
            throw IllegalStateException("Path $entityPath has fewer key values than keys of field $fieldName")
        }
        val keyValues = segments.subList(index, index + keyNames.size)
        index += keyNames.size
        current = when (field) {
            is MutableSingleFieldModel -> {
                // Key segments of single compositions only address the entity;
                // its values (including keys) come from `_source` when decoded.
                field.getOrNewValue() as MutableEntityModel
            }
            is MutableSetFieldModel -> getOrCreateSetEntity(field, entityPath, keyNames, keyValues)
            else -> throw IllegalStateException("Path $entityPath traverses unsupported field $fieldName")
        }
    }
    return current
}

/** Splits an entity path into unescaped segments (without the leading empty segment). */
private fun splitPath(entityPath: String): List<String> {
    val segments = mutableListOf<String>()
    val current = StringBuilder()
    var index = 1 // skip the leading `/`
    while (index < entityPath.length) {
        val character = entityPath[index]
        if (character == '\\' && index + 1 < entityPath.length) {
            current.append(entityPath[index + 1])
            index += 2
        } else if (character == '/') {
            segments.add(current.toString())
            current.clear()
            index += 1
        } else {
            current.append(character)
            index += 1
        }
    }
    segments.add(current.toString())
    return segments
}

/** Leaf key-field names of an entity meta, expanding composition keys (same flattening as entity paths). */
private fun flattenedKeyNames(entityMeta: EntityModel): List<String> {
    val names = mutableListOf<String>()
    getKeyFieldsMeta(entityMeta).forEach { keyMeta ->
        if (getFieldTypeMeta(keyMeta) == FieldType.COMPOSITION) {
            val keyTargetMeta = getMetaModelResolved(keyMeta)?.compositionMeta
                ?: throw IllegalStateException("Composition key ${getMetaName(keyMeta)} has no target entity")
            names.addAll(flattenedKeyNames(keyTargetMeta))
        } else names.add(getMetaName(keyMeta))
    }
    return names
}

/** Finds the set entity with the given key values, creating (with keys set) and adding it when missing. */
private fun getOrCreateSetEntity(
    setField: MutableSetFieldModel,
    entityPath: String,
    keyNames: List<String>,
    keyValues: List<String>
): MutableEntityModel {
    findSetEntity(setField, keyNames, keyValues)?.let { return it }
    val fresh = setField.getOrNewValue() as MutableEntityModel
    keyNames.zip(keyValues).forEach { (keyName, keyValue) -> setKeyFromString(fresh, entityPath, keyName, keyValue) }
    setField.addValue(fresh)
    return fresh
}

/** Finds a set value whose keys render to the given path key strings (mirrors path key encoding). */
private fun findSetEntity(
    setField: MutableSetFieldModel,
    keyNames: List<String>,
    keyValues: List<String>
): MutableEntityModel? {
    outer@ for (candidate in setField.values) {
        candidate as EntityModel
        for ((keyName, keyValue) in keyNames.zip(keyValues)) {
            val keyField = candidate.getField(keyName) as? SingleFieldModel ?: continue@outer
            val keyElement = keyField.value ?: continue@outer
            if (keyToPathString(keyField, keyElement) != keyValue) continue@outer
        }
        return candidate as MutableEntityModel
    }
    return null
}

/** Renders a key value the way entity paths encode it (mirrors core `ModelPathStack`). */
private fun keyToPathString(keyField: SingleFieldModel, keyElement: ElementModel): String =
    when (getFieldType(keyField)) {
        FieldType.BLOB -> encodeBase64((keyElement as PrimitiveModel).value as ByteArray)
        FieldType.ENUMERATION -> (keyElement as EnumerationModel).value
        else -> (keyElement as PrimitiveModel).value.toString()
    }

/** Sets a key field from its path string, parsing it into the key's typed value. */
private fun setKeyFromString(entity: MutableEntityModel, entityPath: String, keyName: String, keyString: String) {
    val field = try {
        entity.getOrNewField(keyName) as MutableSingleFieldModel
    } catch (e: IllegalStateException) {
        throw IllegalStateException("Path $entityPath has unknown key $keyName")
    }
    when (getFieldType(field)) {
        FieldType.ENUMERATION -> {
            val ok = (field.getOrNewValue() as MutableEnumerationModel).setValue(keyString)
            if (!ok) throw IllegalStateException("Path $entityPath has invalid key value $keyString for key $keyName")
        }
        FieldType.ASSOCIATION,
        FieldType.COMPOSITION,
        FieldType.PASSWORD1WAY,
        FieldType.PASSWORD2WAY,
        FieldType.ALIAS -> throw IllegalStateException("Path $entityPath has unsupported key $keyName")
        else -> {
            val ok = (field.getOrNewValue() as MutablePrimitiveModel).setValue(keyString)
            if (!ok) throw IllegalStateException("Path $entityPath has invalid key value $keyString for key $keyName")
        }
    }
}

/** Decodes one `_source` field into the response entity. Null values are skipped (stored docs omit nulls). */
private fun setResponseField(entity: MutableEntityModel, entityPath: String, fieldName: String, value: Any?) {
    if (value == null) return
    val field = try {
        entity.getOrNewField(fieldName)
    } catch (e: IllegalStateException) {
        throw IllegalStateException("Entity $entityPath has unknown field $fieldName")
    }
    when (getFieldType(field)) {
        // Compositions are stored as their own documents, never inline. A composition
        // value reaches here only for single-value entity delegates (work-plan Step 5).
        FieldType.COMPOSITION ->
            throw IllegalStateException("Entity $entityPath has inline value for composition $fieldName")
        FieldType.ASSOCIATION,
        FieldType.PASSWORD1WAY,
        FieldType.PASSWORD2WAY -> decodeNestedField(entityPath, fieldName, field, value)
        FieldType.ENUMERATION -> {
            val text = value as? String
                ?: throw IllegalStateException("Entity $entityPath has non-string value for enumeration $fieldName")
            val ok = ((field as MutableSingleFieldModel).getOrNewValue() as MutableEnumerationModel).setValue(text)
            if (!ok) throw IllegalStateException("Entity $entityPath has invalid value $text for enumeration $fieldName")
        }
        FieldType.BLOB -> {
            val text = value as? String
                ?: throw IllegalStateException("Entity $entityPath has non-string value for blob $fieldName")
            val bytes = try {
                decodeBase64(text)
            } catch (e: IllegalArgumentException) {
                throw IllegalStateException("Entity $entityPath has invalid base-64 value for blob $fieldName")
            }
            ((field as MutableSingleFieldModel).getOrNewValue() as MutablePrimitiveModel).value = bytes
        }
        FieldType.ALIAS -> throw IllegalStateException("Alias fields are not supported in entity $entityPath")
        else -> setPrimitiveField(entityPath, fieldName, field, value)
    }
}

/** Decodes a password or association value (stored as a nested JSON object) with the model's JSON codec. */
private fun decodeNestedField(entityPath: String, fieldName: String, field: FieldModel, value: Any?) {
    if (value !is Map<*, *>) {
        throw IllegalStateException("Entity $entityPath has non-object value for field $fieldName")
    }
    val singleField = field as MutableSingleFieldModel
    val json = jsonMapper.writeValueAsString(value)
    val errors = decodeJsonField(Buffer().writeUtf8(json), singleField)
    if (errors.isNotEmpty()) {
        throw IllegalStateException(
            "Entity $entityPath has undecodable value for field $fieldName: ${errors.joinToString("; ")}"
        )
    }
}

/** Decodes a primitive, timestamp, string, or UUID value from its JSON-deserialized form. */
private fun setPrimitiveField(entityPath: String, fieldName: String, field: FieldModel, value: Any?) {
    fun fail(expected: String): Nothing =
        throw IllegalStateException("Entity $entityPath has non-$expected value for field $fieldName")
    val converted: Any = when (getFieldType(field)) {
        FieldType.BOOLEAN -> value as? Boolean ?: fail("boolean")
        FieldType.UINT8 -> (value as? Number ?: fail("numeric")).toInt().toUByte()
        FieldType.UINT16 -> (value as? Number ?: fail("numeric")).toInt().toUShort()
        FieldType.UINT32 -> (value as? Number ?: fail("numeric")).toLong().toUInt()
        FieldType.UINT64 -> toULong(value, entityPath, fieldName)
        FieldType.INT8 -> (value as? Number ?: fail("numeric")).toByte()
        FieldType.INT16 -> (value as? Number ?: fail("numeric")).toShort()
        FieldType.INT32 -> (value as? Number ?: fail("numeric")).toInt()
        FieldType.INT64 -> (value as? Number ?: fail("numeric")).toLong()
        FieldType.FLOAT -> (value as? Number ?: fail("numeric")).toFloat()
        FieldType.DOUBLE -> (value as? Number ?: fail("numeric")).toDouble()
        FieldType.BIG_INTEGER -> (value as? Number ?: value as? String ?: fail("numeric")).toString().toBigInteger()
        FieldType.BIG_DECIMAL -> value.toString().toBigDecimal()
        // Stored as epoch milliseconds (the mapping uses `date` with `epoch_millis` format).
        FieldType.TIMESTAMP -> toULong(value, entityPath, fieldName)
        FieldType.STRING -> value as? String ?: fail("string")
        FieldType.UUID -> {
            val text = value as? String ?: fail("string")
            try {
                java.util.UUID.fromString(text)
            } catch (e: IllegalArgumentException) {
                throw IllegalStateException("Entity $entityPath has invalid UUID value for field $fieldName")
            }
            text
        }
        else -> throw IllegalStateException("Entity $entityPath has unsupported field $fieldName")
    }
    ((field as MutableSingleFieldModel).getOrNewValue() as MutablePrimitiveModel).value = converted
}

/** Converts a JSON number (or its string form, for values beyond `Long` range) to `ULong`. */
private fun toULong(value: Any?, entityPath: String, fieldName: String): ULong {
    if (value is Number) {
        if (value is java.math.BigInteger) return value.toString().toULong()
        return value.toLong().toULong()
    }
    if (value is String) return value.toULong()
    throw IllegalStateException("Entity $entityPath has non-numeric value for field $fieldName")
}


