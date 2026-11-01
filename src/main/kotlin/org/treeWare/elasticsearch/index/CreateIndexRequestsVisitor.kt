package org.treeWare.elasticsearch.index

import co.elastic.clients.elasticsearch._types.mapping.Property
import co.elastic.clients.elasticsearch._types.mapping.TypeMapping
import co.elastic.clients.elasticsearch.indices.CreateIndexRequest
import co.elastic.clients.util.ObjectBuilder
import org.treeWare.elasticsearch.operator.delegate.ElasticsearchMappingEntityDelegate
import org.treeWare.elasticsearch.util.getCompositionKeyLeafFieldName
import org.treeWare.metaModel.FieldType
import org.treeWare.metaModel.getFieldTypeMeta
import org.treeWare.metaModel.getKeyFieldsMeta
import org.treeWare.metaModel.getMetaName
import org.treeWare.metaModel.isKeyFieldMeta
import org.treeWare.metaModel.traversal.AbstractLeader1MetaModelVisitor
import org.treeWare.model.core.EntityModel
import org.treeWare.model.core.getMetaModelResolved
import org.treeWare.model.operator.EntityDelegateRegistry
import org.treeWare.model.traversal.TraversalAction

/**
 * Name of the document field that stores the tree-ware path of the entity instance.
 * Every index mapping contains this field as a `keyword` so that documents can be
 * addressed by path (`_id` = `entity_path_`) and grouped by path when reading.
 */
const val ENTITY_PATH_FIELD_NAME = "entity_path_"

class CreateIndexRequestsVisitor(
    private val mappingEntityDelegates: EntityDelegateRegistry<ElasticsearchMappingEntityDelegate>? = null
) : AbstractLeader1MetaModelVisitor<TraversalAction>(TraversalAction.CONTINUE) {
    val indexRequests = mutableListOf<CreateIndexRequest>()
    private var currentEntityName: String? = null
    private var currentTypeMappingBuilder: TypeMapping.Builder? = null

    override fun visitEntityMeta(leaderEntityMeta1: EntityModel): TraversalAction {
        currentEntityName = getMetaName(leaderEntityMeta1)
        currentTypeMappingBuilder = TypeMapping.Builder()
        // Path of the entity instance; also used as the document `_id` (see work plan).
        currentTypeMappingBuilder?.properties(ENTITY_PATH_FIELD_NAME) { p: Property.Builder -> p.keyword { it } }
        return TraversalAction.CONTINUE
    }

    override fun visitFieldMeta(leaderFieldMeta1: EntityModel): TraversalAction {
        val builder = currentTypeMappingBuilder ?: return TraversalAction.CONTINUE
        val fieldName = getMetaName(leaderFieldMeta1)
        val fieldType = getFieldTypeMeta(leaderFieldMeta1) ?: return TraversalAction.CONTINUE
        // Compositions are stored as their own documents in their entity's
        // dedicated index, so they are skipped — except composition keys, whose
        // leaves are stored flattened at the top level of this entity's document
        // under fully-qualified names (`city__name`), and compositions with a
        // registered mapping delegate, which are stored inline and mapped with
        // the delegate.
        if (fieldType == FieldType.COMPOSITION) {
            val mappingDelegate = findMappingDelegate(leaderFieldMeta1)
            if (mappingDelegate != null) builder.properties(fieldName) { mappingDelegate.mapProperty(it) }
            else if (isKeyFieldMeta(leaderFieldMeta1)) addCompositionKeyLeafMappings(builder, leaderFieldMeta1)
            return TraversalAction.CONTINUE
        }

        builder.properties(fieldName) { p: Property.Builder -> mapFieldType(p, fieldType) }
        return TraversalAction.CONTINUE
    }

    /**
     * Maps the flattened leaves of a composition key as top-level properties with
     * fully-qualified names (`<composition-key-field>__<leaf>`), matching how set
     * stores them. The qualification keeps key leaves from colliding with sibling
     * field names. Composition keys are single-level (core meta-model validation
     * requires key targets to have only primitive keys), so one expansion suffices.
     */
    private fun addCompositionKeyLeafMappings(builder: TypeMapping.Builder, keyFieldMeta: EntityModel) {
        val keyName = getMetaName(keyFieldMeta)
        val keyTargetMeta = getMetaModelResolved(keyFieldMeta)?.compositionMeta
            ?: throw IllegalStateException("Composition key $keyName has no target entity")
        getKeyFieldsMeta(keyTargetMeta).forEach { leafMeta ->
            val leafName = getMetaName(leafMeta)
            val leafType = getFieldTypeMeta(leafMeta)
                ?: throw IllegalStateException("Composition-key leaf $leafName has no field type")
            builder.properties(getCompositionKeyLeafFieldName(keyName, leafName)) { p: Property.Builder ->
                mapFieldType(p, leafType)
            }
        }
    }

    /** Maps a single non-composition field type to its index property. */
    private fun mapFieldType(p: Property.Builder, fieldType: FieldType): ObjectBuilder<Property> =
        when (fieldType) {
            FieldType.BOOLEAN -> p.boolean_ { it }
            FieldType.UINT8 -> p.short_ { it }
            FieldType.UINT16 -> p.integer { it }
            FieldType.UINT32 -> p.long_ { it }
            FieldType.UINT64 -> p.unsignedLong { it }
            FieldType.INT8 -> p.byte_ { it }
            FieldType.INT16 -> p.short_ { it }
            FieldType.INT32 -> p.integer { it }
            FieldType.INT64 -> p.long_ { it }
            FieldType.FLOAT -> p.float_ { it }
            FieldType.DOUBLE -> p.double_ { it }
            FieldType.BIG_INTEGER -> p.keyword { it }
            FieldType.BIG_DECIMAL -> p.keyword { it }
            FieldType.TIMESTAMP -> p.date { it.format("epoch_millis") }
            // Full-text searchable, with a keyword multi-field for exact matches.
            FieldType.STRING -> p.text { t -> t.fields("keyword") { f -> f.keyword { it } } }
            FieldType.UUID -> p.keyword { it }
            FieldType.BLOB -> p.binary { it }
            // Stored as nested JSON objects (hashed/encrypted form for
            // passwords, target keys for associations).
            FieldType.PASSWORD1WAY -> p.nested { it }
            FieldType.PASSWORD2WAY -> p.nested { it }
            FieldType.ALIAS -> p.keyword { it }
            FieldType.ENUMERATION -> p.keyword { it }
            FieldType.ASSOCIATION -> p.nested { it }
            // Unreachable: compositions are skipped before mapping (see above).
            FieldType.COMPOSITION -> error("Composition fields must be skipped, not mapped")
        }

    /** Finds the mapping delegate for a composition field (null when stored as its own document). */
    private fun findMappingDelegate(fieldMeta: EntityModel): ElasticsearchMappingEntityDelegate? {
        val compositionMeta = getMetaModelResolved(fieldMeta)?.compositionMeta ?: return null
        val entityFullName = getMetaModelResolved(compositionMeta)?.fullName ?: return null
        return mappingEntityDelegates?.get(entityFullName)
    }

    override fun leaveEntityMeta(leaderEntityMeta1: EntityModel) {
        if (currentEntityName == null) return
        val typeMappingBuilder = currentTypeMappingBuilder ?: return
        val indexName = getIndexName(leaderEntityMeta1)
        val request = CreateIndexRequest.Builder()
            .index(indexName)
            .mappings(typeMappingBuilder.build())
            .build()
        indexRequests.add(request)
        // reset state
        currentEntityName = null
        currentTypeMappingBuilder = null
    }
}