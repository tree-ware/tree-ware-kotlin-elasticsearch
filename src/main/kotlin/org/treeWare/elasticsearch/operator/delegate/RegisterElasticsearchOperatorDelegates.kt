package org.treeWare.elasticsearch.operator.delegate

import org.treeWare.elasticsearch.operator.CreateIndexRequestsOperatorId
import org.treeWare.elasticsearch.operator.delegate.geoPoint.GeoPointGetEntityDelegate
import org.treeWare.elasticsearch.operator.delegate.geoPoint.GeoPointMappingEntityDelegate
import org.treeWare.elasticsearch.operator.delegate.geoPoint.GeoPointSetEntityDelegate
import org.treeWare.model.operator.GetOperatorId
import org.treeWare.model.operator.OperatorEntityDelegateRegistry
import org.treeWare.model.operator.SetOperatorId

private const val GEO_POINT_ENTITY_NAME = "/org.tree_ware.meta_model.geo/point"

/**
 * Registers the Elasticsearch operator entity delegates (geo-point support),
 * mirroring `registerMySqlOperatorEntityDelegates`.
 */
fun registerElasticsearchOperatorEntityDelegates(registry: OperatorEntityDelegateRegistry) {
    registry.add(
        GEO_POINT_ENTITY_NAME,
        CreateIndexRequestsOperatorId,
        GeoPointMappingEntityDelegate()
    )
    registry.add(
        GEO_POINT_ENTITY_NAME,
        SetOperatorId,
        GeoPointSetEntityDelegate()
    )
    registry.add(
        GEO_POINT_ENTITY_NAME,
        GetOperatorId,
        GeoPointGetEntityDelegate()
    )
}
