// (C) Copyright 2025 Hewlett Packard Enterprise Development LP

package com.hpe.morpheus.harvester.plugin.utils

import com.morpheusdata.core.MorpheusContext
import com.morpheusdata.core.MorpheusServices
import com.morpheusdata.core.synchronous.cloud.MorpheusSynchronousCloudService
import com.morpheusdata.core.synchronous.compute.MorpheusSynchronousComputeServerGroupService
import com.morpheusdata.model.Cloud
import com.morpheusdata.model.CloudType
import com.morpheusdata.model.ComputeServerGroup
import spock.lang.Specification

/**
 * The in-memory Harvester connection of a cloud: nothing is saved to Morpheus.
 */
class HarvesterConnectionsSpec extends Specification {

    MorpheusContext context = Mock(MorpheusContext)
    MorpheusServices services = Mock(MorpheusServices)
    MorpheusSynchronousCloudService cloudService = Mock(MorpheusSynchronousCloudService)
    MorpheusSynchronousComputeServerGroupService clusterService = Mock(MorpheusSynchronousComputeServerGroupService)

    def setup() {
        HarvesterConnections.clearCache()
        context.getServices() >> services
        services.getCloud() >> cloudService
        services.getCluster() >> clusterService
    }

    def cleanup() {
        HarvesterConnections.clearCache()
    }

    private static Cloud cloud(Map config, String typeCode = HarvesterConstants.CLOUD_PROVIDER_CODE) {
        Cloud c = new Cloud(name: 'harv', serviceUrl: 'https://10.0.0.10')
        c.id = 7L
        c.cloudType = new CloudType(code: typeCode)
        c.accountCredentialLoaded = true
        c.setConfigMap(config)
        return c
    }

    def "the connection key is the stored one, otherwise the cloud's id negated"() {
        expect:
        HarvesterConnections.connectionKey(cloud([harvesterConnectionId: '55'])) == 55L
        HarvesterConnections.connectionKey(cloud([:])) == -7L
        HarvesterConnections.storedKey(cloud([:])) == null
        HarvesterConnections.storedKey(cloud([harvesterConnectionId: 'junk'])) == null
        HarvesterConnections.connectionKey(null) == null
    }

    def "build makes an unsaved connection from the cloud's settings"() {
        when:
        def connection = HarvesterConnections.build(cloud([:]), 55L, [apiUrl: 'https://10.0.0.10', apiKey: 'token-a:b'], true)

        then:
        connection.id == 55L
        connection.category == 'harvester.cloud.7'
        connection.serviceUrl == 'https://10.0.0.10'
        connection.serviceToken == 'token-a:b'
        connection.cloud.id == 7L
        0 * clusterService._
    }

    def "forCloud builds the connection and skips clouds of another type"() {
        expect: "connections are cached by cloud id, so each check starts with an empty cache"
        HarvesterConnections.forCloud(context, cloud([apiKey: 'token-a:b', harvesterConnectionId: '55'])).id == 55L

        when:
        HarvesterConnections.clearCache()

        then:
        HarvesterConnections.forCloud(context, cloud([apiKey: 'token-a:b'], 'other')) == null
        HarvesterConnections.forCloud(context, null) == null
    }

    def "byId resolves a negative key from the cloud's id"() {
        when:
        def connection = HarvesterConnections.byId(context, -7L)

        then:
        1 * cloudService.get(7L) >> cloud([apiKey: 'token-a:b'])
        0 * clusterService.get(_)
        connection.id == -7L
        connection.serviceToken == 'token-a:b'
    }

    def "byId uses an old cluster record while it still exists"() {
        given:
        def legacy = new ComputeServerGroup(id: 55L)

        when:
        def connection = HarvesterConnections.byId(context, 55L)

        then:
        1 * clusterService.get(55L) >> legacy
        connection.is(legacy)
    }

    def "byId finds the cloud that kept an old record's id once the record is gone"() {
        when:
        def connection = HarvesterConnections.byId(context, 55L)

        then:
        1 * clusterService.get(55L) >> null
        1 * cloudService.list(_) >> [cloud([apiKey: 'token-x'], 'other'), cloud([apiKey: 'token-a:b', harvesterConnectionId: '55'])]
        connection.id == 55L
        connection.serviceToken == 'token-a:b'
    }

    def "byId remembers the cloud of a key built by the refresh"() {
        given:
        def c = cloud([apiKey: 'token-a:b', harvesterConnectionId: '55'])
        HarvesterConnections.remember(HarvesterConnections.build(c, 55L, [apiUrl: c.serviceUrl, apiKey: 'token-a:b'], false))

        when:
        def connection = HarvesterConnections.byId(context, 55L)

        then:
        1 * clusterService.get(55L) >> null
        0 * cloudService.list(_)
        connection.id == 55L
    }

    def "byId returns null for no key"() {
        expect:
        HarvesterConnections.byId(context, null) == null
        HarvesterConnections.byId(context, 0L) == null
    }
}
