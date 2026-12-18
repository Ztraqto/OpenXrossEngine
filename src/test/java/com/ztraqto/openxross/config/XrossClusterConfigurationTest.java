package com.ztraqto.openxross.config;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class XrossClusterConfigurationTest {
    @Test void shardOwnershipDefaultsToHourlyRenewalWithAThreeHourLease() {
        var config = XrossClusterConfiguration.builder().mode(XrossClusterMode.STATIC).shardFailover(true).build();
        assertEquals(10, config.heartbeatSeconds());
        assertEquals(3600, config.shardLeaseRenewalSeconds());
        assertEquals(10801, config.shardLeaseSeconds());
        var rollback = XrossClusterConfiguration.builder().shardLeaseRenewalSeconds(10).build();
        assertEquals(45, rollback.shardLeaseSeconds());
        assertThrows(IllegalArgumentException.class, () -> XrossClusterConfiguration.builder().shardLeaseRenewalSeconds(0).build());
    }

    @Test
    void failoverNeedsExplicitCapacityAndWorksWithoutAnExternalController() {
        assertThrows(IllegalArgumentException.class, () -> XrossClusterConfiguration.builder()
                .mode(XrossClusterMode.STATIC).shardFailover(true).failoverEligible(true).build());
        var local = XrossClusterConfiguration.builder().mode(XrossClusterMode.STATIC).shardFailover(true)
                .failoverEligible(true).maxShardsPerNode(2).build();
        assertTrue(local.shardFailover()); assertTrue(local.failoverEligible()); assertNull(local.failoverPolicyFile());
    }
    @Test
    void supervisorCliFlagsAreParsedIntoGenericEngineConfiguration() throws Exception {
        java.nio.file.Path config = java.nio.file.Files.createTempFile("xross-failover-", ".json");
        try {
            java.nio.file.Files.writeString(config, "{\"discord\":{\"token\":\"test-token\"},\"systemPlugins\":{\"databaseProvider\":\"external\"}}");
            var engine = XrossArguments.parse(new String[]{"--config",config.toString(),"--mode","bot","--cluster-mode","static",
                    "--cluster-shard-failover","true","--cluster-failover-eligible","false","--cluster-max-shards","2",
                    "--cluster-failover-policy-file",".runtime/policy.json","--cluster-runtime-status-file",".runtime/status.json"});
            assertTrue(engine.cluster().shardFailover()); assertEquals(2,engine.cluster().maxShardsPerNode());
            assertEquals(".runtime/policy.json",engine.cluster().failoverPolicyFile());
            assertEquals(".runtime/status.json",engine.cluster().runtimeStatusFile());
        } finally { java.nio.file.Files.deleteIfExists(config); XrossLocalConfiguration.loadDefault(); }
    }
    @Test
    void autoClusterValidatesFailClosedTiming() {
        assertThrows(IllegalArgumentException.class, () -> XrossClusterConfiguration.builder()
                .mode(XrossClusterMode.AUTO)
                .nodeId("node-a")
                .coordinationLossTimeoutSeconds(30)
                .nodeTimeoutSeconds(30)
                .build());
    }

    @Test
    void autoClusterAcceptsUniqueNodeConfiguration() {
        var configuration = XrossClusterConfiguration.builder()
                .mode(XrossClusterMode.AUTO)
                .clusterId("prod")
                .nodeId("node-a")
                .maxShardsPerNode(8)
                .build();
        assertTrue(configuration.autoManaged());
        assertEquals("prod", configuration.clusterId());
        assertEquals("node-a", configuration.nodeId());
        assertEquals(8, configuration.maxShardsPerNode());
    }
}
