package org.treeWare.elasticsearch.operator

import co.elastic.clients.elasticsearch.indices.CreateIndexRequest
import org.treeWare.elasticsearch.index.CreateIndexRequestsVisitor
import org.treeWare.elasticsearch.operator.delegate.ElasticsearchMappingEntityDelegate
import org.treeWare.metaModel.traversal.metaModelForEach
import org.treeWare.model.core.EntityModel
import org.treeWare.model.operator.EntityDelegateRegistry
import org.treeWare.model.operator.OperatorId

/** Operator ID for mapping-generation entity delegates (the DDL-generation analog). */
object CreateIndexRequestsOperatorId : OperatorId<ElasticsearchMappingEntityDelegate>

/**
 * Generates a list of CreateIndexRequest instances for all entities in the meta-model.
 * The index name for each entity is a concatenation of the package name and entity name with "__" as separator.
 * Each non-composition field in the entity is added as a property in the index mappings with a type derived
 * from the meta-model field type. Composition fields are skipped: every entity instance is stored as its own
 * document in its entity's dedicated index, so compositions need no mappings — except composition keys, whose
 * leaves are stored flattened at the top level of the document under fully-qualified names
 * (`<composition-key-field>__<leaf>`) and mapped the same way. Password and association fields
 * are mapped to `nested` since their values are stored as nested JSON objects in documents.
 * Every mapping also contains a `entity_path_` keyword field identifying the entity instance's tree-ware path.
 *
 * String fields are mapped to `text` (with a `keyword` multi-field for exact matches) so that any text in any
 * field can be found with full-text search. All other field types keep exact-match mappings (`keyword`,
 * numbers, `boolean`, `date`, `binary`).
 *
 * @param metaModel The meta-model to process.
 * @param mappingEntityDelegates Mapping delegates for compositions stored inline
 * (e.g. geo-point); other compositions are skipped.
 * @return A list of CreateIndexRequest instances, one for each entity in the meta-model.
 */
fun createIndexRequests(
    metaModel: EntityModel,
    mappingEntityDelegates: EntityDelegateRegistry<ElasticsearchMappingEntityDelegate>? = null
): List<CreateIndexRequest> {
    val visitor = CreateIndexRequestsVisitor(mappingEntityDelegates)
    metaModelForEach(metaModel, visitor)
    return visitor.indexRequests
}
