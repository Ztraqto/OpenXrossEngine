package com.ztraqto.openxross.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.ztraqto.openxross.api.command.CommandContext;
import com.ztraqto.openxross.api.command.SlashCommand;
import com.ztraqto.openxross.api.plugin.PluginMeta;
import com.ztraqto.openxross.api.plugin.XrossPlugin;
import com.ztraqto.openxross.api.rollout.Ring;
import com.ztraqto.openxross.api.rollout.RingRollout;
import com.ztraqto.openxross.api.rollout.RingRolloutDefinition;
import com.ztraqto.openxross.core.rollout.RingRolloutEngine;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CommandServiceRingGateTest {
    private static final List<String> RINGS = List.of("Private", "Experimental", "Preview", "Beta", "Master_Release");
    private static final long PRIVATE_GUILD = 123456789012345678L;
    private static final long OTHER_GUILD = 223456789012345679L;

    @Ring("Preview")
    static final class PreviewCommand extends SlashCommand {
        PreviewCommand() { super("preview-cmd", "preview"); }
        @Override public void execute(CommandContext context) { }
    }

    @Ring("GA")
    static final class UnknownRingCommand extends SlashCommand {
        UnknownRingCommand() { super("unknown-ring", "unknown"); }
        @Override public void execute(CommandContext context) { }
    }

    @Ring(value = "Private", feature = "demo.new_command")
    static final class FeatureCommand extends SlashCommand {
        FeatureCommand() { super("feature-cmd", "feature"); }
        @Override public void execute(CommandContext context) { }
    }

    static final class PlainCommand extends SlashCommand {
        PlainCommand() { super("plain-cmd", "plain"); }
        @Override public void execute(CommandContext context) { }
    }

    static final class DemoPlugin extends XrossPlugin { }

    private static XrossPlugin plugin(RingRollout rollout) throws Exception {
        DemoPlugin plugin = new DemoPlugin();
        PluginMeta meta = new PluginMeta();
        meta.setId("demo");
        meta.setName("Demo");
        Field metaField = XrossPlugin.class.getDeclaredField("meta");
        metaField.setAccessible(true);
        metaField.set(plugin, meta);
        Field rolloutField = XrossPlugin.class.getDeclaredField("ringRollout");
        rolloutField.setAccessible(true);
        rolloutField.set(plugin, rollout);
        return plugin;
    }

    private static RingRolloutEngine rollout() throws Exception {
        RingRolloutEngine engine = new RingRolloutEngine(new RingRolloutDefinition("demo", RINGS, "Master_Release"), () -> 1, () -> 1L);
        engine.apply(new ObjectMapper().readTree("""
                {"schema":"oxe.ring-rollout/1","service":"demo","revision":1,
                 "rings":["Private","Experimental","Preview","Beta","Master_Release"],"defaultRing":"Master_Release",
                 "totalShards":1,"shardRings":{},"guildRings":{"123456789012345678":"Private"},
                 "features":{"demo.new_command":{"guilds":{"223456789012345679":"on"}}}}
                """));
        return engine;
    }

    @Test
    void ringGateFollowsResolvedRing() throws Exception {
        CommandService service = new CommandService(null, null);
        XrossPlugin plugin = plugin(rollout());
        PreviewCommand command = new PreviewCommand();
        service.register(plugin, command);
        assertTrue(CommandService.ringPermits(command, PRIVATE_GUILD));
        assertFalse(CommandService.ringPermits(command, OTHER_GUILD));
        assertFalse(CommandService.ringPermits(command, (Long) null));
    }

    @Test
    void featureGateUsesLivePolicy() throws Exception {
        CommandService service = new CommandService(null, null);
        XrossPlugin plugin = plugin(rollout());
        FeatureCommand command = new FeatureCommand();
        service.register(plugin, command);
        assertTrue(CommandService.ringPermits(command, PRIVATE_GUILD), "default rollout Private covers the Private guild");
        assertTrue(CommandService.ringPermits(command, OTHER_GUILD), "guild override turns it on");
    }

    @Test
    void registrationFailsWithoutRolloutOrWithUnknownRing() throws Exception {
        CommandService service = new CommandService(null, null);
        assertThrows(IllegalStateException.class, () -> service.register(plugin(null), new PreviewCommand()));
        assertThrows(IllegalStateException.class, () -> service.register(plugin(rollout()), new UnknownRingCommand()));
        assertThrows(IllegalStateException.class, () -> service.register(null, new PreviewCommand()));
    }

    @Test
    void unannotatedCommandsAreUnaffected() throws Exception {
        CommandService service = new CommandService(null, null);
        PlainCommand command = new PlainCommand();
        service.register(plugin(null), command);
        assertTrue(CommandService.ringPermits(command, OTHER_GUILD));
    }
}
