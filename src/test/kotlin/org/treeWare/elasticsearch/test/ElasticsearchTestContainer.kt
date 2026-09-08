package org.treeWare.elasticsearch.test

import co.elastic.clients.elasticsearch.ElasticsearchClient
import co.elastic.clients.json.jackson.JacksonJsonpMapper
import co.elastic.clients.transport.rest_client.RestClientTransport
import org.apache.http.HttpHost
import org.elasticsearch.client.RestClient
import org.testcontainers.elasticsearch.ElasticsearchContainer
import org.testcontainers.utility.DockerImageName

/**
 * Single-node Elasticsearch for integration tests (mirroring
 * `MySqlTestContainer` in tree-ware-kotlin-mysql).
 *
 * Runs `docker.elastic.co/elasticsearch/elasticsearch:9.0.3` (matching the
 * `elasticsearch-java` client version) with security disabled, so tests use a
 * plain HTTP client with no certificates or credentials.
 */
object ElasticsearchTestContainer {
    private val container =
        ElasticsearchContainer(DockerImageName.parse("docker.elastic.co/elasticsearch/elasticsearch:9.0.3"))
            .withEnv("discovery.type", "single-node")
            .withEnv("xpack.security.enabled", "false")
            .withEnv("ES_JAVA_OPTS", "-Xms512m -Xmx512m")

    init {
        container.start()
    }

    fun newClient(): ElasticsearchClient {
        val restClient = RestClient.builder(HttpHost(container.host, container.getMappedPort(9200))).build()
        return ElasticsearchClient(RestClientTransport(restClient, JacksonJsonpMapper()))
    }
}
