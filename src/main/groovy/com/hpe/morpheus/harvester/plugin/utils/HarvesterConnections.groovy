// (C) Copyright 2025 Hewlett Packard Enterprise Development LP

package com.hpe.morpheus.harvester.plugin.utils

import com.hpe.morpheus.harvester.plugin.HpeHarvesterCloudProvider
import com.morpheusdata.core.MorpheusContext
import com.morpheusdata.core.data.DataQuery
import com.morpheusdata.model.Cloud
import com.morpheusdata.model.ComputeServer
import com.morpheusdata.model.ComputeServerGroup
import groovy.util.logging.Slf4j

import java.util.concurrent.ConcurrentHashMap

/**
 * The Harvester connection of a cloud: its API URL, credentials and settings, held in an in-memory
 * {@link ComputeServerGroup} that is never saved, so the plugin adds no cluster to Morpheus.
 *
 * The connection's id is the cloud's connection key, which the synced records carry in their categories
 * (pools, datastores, volumes, VMs, images). A cloud that had a saved connection record (earlier versions) keeps that
 * record's id as its key, so nothing is synced again; a new cloud uses its own id, negated, which can't clash with a
 * real record id. The key is stored in the cloud's config ({@link #CONFIG_CONNECTION_ID}).
 */
@Slf4j
class HarvesterConnections {

    /** Cloud config key holding the connection key */
    static final String CONFIG_CONNECTION_ID = 'harvesterConnectionId'

    private static final long CACHE_TTL_MS = 60 * 1000L
    /** cloud id → [connection, time] */
    private static final Map<Long, List> BY_CLOUD = new ConcurrentHashMap<>()
    /** connection key → cloud id */
    private static final Map<Long, Long> CLOUD_BY_KEY = new ConcurrentHashMap<>()

    /** The connection key stored on the cloud, or null when it has none yet */
    static Long storedKey(Cloud cloud) {
        String value = cloud?.getConfigProperty(CONFIG_CONNECTION_ID)?.toString()
        return value?.isLong() ? value.toLong() : null
    }

    /** The connection key of a cloud: the stored one, otherwise the cloud's id negated */
    static Long connectionKey(Cloud cloud) {
        return storedKey(cloud) ?: (cloud?.id ? -cloud.id : null)
    }

    /**
     * Builds the in-memory connection of a cloud.
     * @param credentials [apiUrl, apiKey, username, password]
     */
    static ComputeServerGroup build(Cloud cloud, Long key, Map credentials, boolean importExisting) {
        String category = "${HarvesterConstants.CATEGORY_CLOUD_CLUSTER_PREFIX}${cloud?.id}".toString()
        ComputeServerGroup connection = new ComputeServerGroup(
                id: key,
                uuid: "harvester-cloud-${cloud?.id}".toString(),
                name: cloud?.name,
                code: category,
                category: category,
                description: "Harvester connection for cloud ${cloud?.name}".toString(),
                cloud: cloud,
                owner: cloud?.owner ?: cloud?.account,
                visibility: 'private',
                enabled: true,
                managed: false,
                discovered: false,
                provisionComplete: true
        )
        HpeHarvesterCloudProvider.applySettings(connection, cloud, credentials ?: [:], importExisting)
        return connection
    }

    /** Keeps a connection built by the cloud refresh, so lookups in the next minute don't rebuild it */
    static void remember(ComputeServerGroup connection) {
        Long cloudId = connection?.cloud?.id
        if (cloudId) {
            BY_CLOUD.put(cloudId, [connection, System.currentTimeMillis()])
            if (connection.id) CLOUD_BY_KEY.put(connection.id, cloudId)
        }
    }

    static void forget(Long cloudId) {
        if (cloudId) BY_CLOUD.remove(cloudId)
    }

    static void clearCache() {
        BY_CLOUD.clear()
        CLOUD_BY_KEY.clear()
    }

    /** The API URL and credentials of a cloud (API key, stored Morpheus credential, or username and password) */
    static Map credentials(MorpheusContext morpheusContext, Cloud cloud) {
        Map rtn = [apiUrl: cloud?.serviceUrl?.trim(), apiKey: null, username: null, password: null]
        rtn.apiKey = (cloud?.getConfigProperty(HpeHarvesterCloudProvider.CONFIG_API_KEY) as String)?.trim() ?: null
        String username = null
        String password = null
        if (cloud?.id) {
            try {
                Map auth = DBUtils.getAuthConfig(morpheusContext, cloud) as Map
                username = auth?.apiUsername
                password = auth?.apiPassword
            } catch (Exception e) {
                log.debug("Harvester: unable to read the stored credential of cloud ${cloud.name}: ${e.message}")
            }
        }
        username = username ?: (cloud?.getConfigProperty(HpeHarvesterCloudProvider.CONFIG_USERNAME) as String) ?: cloud?.serviceUsername
        password = password ?: (cloud?.getConfigProperty(HpeHarvesterCloudProvider.CONFIG_PASSWORD) as String) ?: cloud?.servicePassword
        rtn.username = username?.trim() ?: null
        rtn.password = password ?: null
        return rtn
    }

    /** The connection of a cloud (loaded in full when only its id is known) */
    static ComputeServerGroup forCloud(MorpheusContext morpheusContext, Cloud cloud) {
        if (!cloud?.id) return null
        List cached = BY_CLOUD.get(cloud.id)
        if (cached && System.currentTimeMillis() - (cached[1] as long) < CACHE_TTL_MS) {
            return cached[0] as ComputeServerGroup
        }
        Cloud full = cloud
        if (!cloud.serviceUrl || cloud.cloudType == null) {
            try {
                full = morpheusContext.services.cloud.get(cloud.id) ?: cloud
            } catch (Exception e) {
                log.debug("Harvester: unable to load cloud ${cloud.id}: ${e.message}")
            }
        }
        if (full.cloudType?.code && full.cloudType.code != HarvesterConstants.CLOUD_PROVIDER_CODE) {
            return null
        }
        ComputeServerGroup connection = build(full, connectionKey(full), credentials(morpheusContext, full),
                HpeHarvesterCloudProvider.isImportExisting(full))
        remember(connection)
        return connection
    }

    static ComputeServerGroup forCloudId(MorpheusContext morpheusContext, Long cloudId) {
        if (!cloudId) return null
        List cached = BY_CLOUD.get(cloudId)
        if (cached && System.currentTimeMillis() - (cached[1] as long) < CACHE_TTL_MS) {
            return cached[0] as ComputeServerGroup
        }
        try {
            Cloud cloud = morpheusContext.services.cloud.get(cloudId)
            return cloud ? forCloud(morpheusContext, cloud) : null
        } catch (Exception e) {
            log.warn("Harvester: unable to load cloud ${cloudId}: ${e.message}")
            return null
        }
    }

    /**
     * The connection with this key (the id the synced records carry): a negative key is a cloud's id; a positive one
     * is the id of a connection record from earlier versions, which is used while it still exists, otherwise the
     * Harvester cloud that kept it as its key.
     */
    static ComputeServerGroup byId(MorpheusContext morpheusContext, Long key) {
        if (key == null || key == 0L) return null
        if (key < 0L) return forCloudId(morpheusContext, -key)
        // the record of an earlier version, until the cloud refresh has removed it
        try {
            ComputeServerGroup legacy = morpheusContext.services.cluster.get(key)
            if (legacy) return legacy
        } catch (Exception e) {
            log.debug("Harvester: connection record ${key} lookup failed: ${e.message}")
        }
        Long cloudId = CLOUD_BY_KEY.get(key)
        if (cloudId) {
            ComputeServerGroup connection = forCloudId(morpheusContext, cloudId)
            if (connection) return connection
        }
        try {
            Cloud cloud = morpheusContext.services.cloud.list(new DataQuery())?.find { Cloud c ->
                c?.cloudType?.code == HarvesterConstants.CLOUD_PROVIDER_CODE && storedKey(c) == key
            }
            return cloud ? forCloud(morpheusContext, cloud) : null
        } catch (Exception e) {
            log.warn("Harvester: unable to find the cloud of Harvester connection ${key}: ${e.message}")
            return null
        }
    }

    /** The connection of a Harvester VM or host, from its cloud, else from its resource pool */
    static ComputeServerGroup forServer(MorpheusContext morpheusContext, ComputeServer server) {
        if (!server) return null
        ComputeServerGroup connection = server.cloud?.id ? forCloudId(morpheusContext, server.cloud.id) : null
        if (connection) return connection
        Long key = CommonUtils.getServerGroupId(server, morpheusContext)
        return key ? byId(morpheusContext, key) : null
    }
}
