package org.treeWare.elasticsearch.operator.delegate.geoPoint

import org.treeWare.elasticsearch.operator.delegate.ElasticsearchGetEntityDelegate
import org.treeWare.model.core.MutableEntityModel
import org.treeWare.model.core.getOrNewMutableSingleEntity
import org.treeWare.model.core.setDoubleSingleField

/**
 * Decodes an Elasticsearch `geo_point` object value (`{"lat": ..., "lon": ...}`;
 * `latitude`/`longitude` keys are also accepted) into a geo `point`
 * composition (`latitude`, `longitude`).
 */
class GeoPointGetEntityDelegate : ElasticsearchGetEntityDelegate {
    override fun decodeSingleValue(
        responseParentEntity: MutableEntityModel,
        fieldName: String,
        value: Any?
    ): List<String> {
        if (value == null) return emptyList()
        val point = value as? Map<*, *>
            ?: return listOf("field $fieldName has non-object geo-point value")
        val latitude = (point["lat"] ?: point["latitude"]) as? Number
            ?: return listOf("field $fieldName has invalid geo-point latitude")
        val longitude = (point["lon"] ?: point["longitude"]) as? Number
            ?: return listOf("field $fieldName has invalid geo-point longitude")
        val pointEntity = getOrNewMutableSingleEntity(responseParentEntity, fieldName)
        setDoubleSingleField(pointEntity, "latitude", latitude.toDouble())
        setDoubleSingleField(pointEntity, "longitude", longitude.toDouble())
        return emptyList()
    }
}
