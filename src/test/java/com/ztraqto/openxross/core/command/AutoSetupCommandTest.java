package com.ztraqto.openxross.core.command;

import net.dv8tion.jda.api.Permission;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.entities.Member;
import net.dv8tion.jda.api.entities.channel.middleman.GuildChannel;
import net.dv8tion.jda.api.exceptions.ErrorResponseException;
import net.dv8tion.jda.api.exceptions.PermissionException;
import net.dv8tion.jda.api.requests.ErrorResponse;
import net.dv8tion.jda.api.requests.Response;
import net.dv8tion.jda.api.requests.restaction.CacheRestAction;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletionException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class AutoSetupCommandTest {

    /** Minimal Member fake: guild-level and channel-level permissions are configured separately. */
    static Member member(long id, Set<Permission> guildPermissions, Set<Permission> channelPermissions) {
        return (Member) Proxy.newProxyInstance(Member.class.getClassLoader(), new Class<?>[] {Member.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getIdLong" -> id;
                    case "hasPermission" -> {
                        boolean channelScoped = args.length == 2;
                        Set<Permission> held = channelScoped ? channelPermissions : guildPermissions;
                        Permission[] requested = (Permission[]) args[channelScoped ? 1 : 0];
                        boolean all = true;
                        for (Permission permission : requested) all &= held.contains(permission);
                        yield all;
                    }
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "equals" -> proxy == args[0];
                    case "toString" -> "Member(" + id + ")";
                    default -> throw new UnsupportedOperationException(method.getName());
                });
    }

    private static final GuildChannel CHANNEL = (GuildChannel) Proxy.newProxyInstance(
            GuildChannel.class.getClassLoader(), new Class<?>[] {GuildChannel.class},
            (proxy, method, args) -> switch (method.getName()) {
                case "hashCode" -> 1;
                case "equals" -> proxy == args[0];
                case "toString" -> "channel";
                default -> throw new UnsupportedOperationException(method.getName());
            });

    private static final Set<Permission> ADMIN = EnumSet.of(Permission.ADMINISTRATOR);
    private static final Set<Permission> MANAGE = EnumSet.of(Permission.MANAGE_PERMISSIONS);

    @Test
    void applyGateRequiresAdministratorAndManagePermissions() {
        Member bot = member(1, Set.of(), MANAGE);
        assertEquals(AutoSetupCommand.ApplyGate.ALLOWED,
                AutoSetupCommand.applyGate(member(2, ADMIN, MANAGE), bot, CHANNEL));
        assertEquals(AutoSetupCommand.ApplyGate.ACTOR_NOT_ADMINISTRATOR,
                AutoSetupCommand.applyGate(member(2, Set.of(), MANAGE), bot, CHANNEL));
        assertEquals(AutoSetupCommand.ApplyGate.ACTOR_NOT_ADMINISTRATOR,
                AutoSetupCommand.applyGate(null, bot, CHANNEL));
        assertEquals(AutoSetupCommand.ApplyGate.ACTOR_CANNOT_MANAGE_PERMISSIONS,
                AutoSetupCommand.applyGate(member(2, ADMIN, Set.of()), bot, CHANNEL));
        assertEquals(AutoSetupCommand.ApplyGate.BOT_CANNOT_MANAGE_PERMISSIONS,
                AutoSetupCommand.applyGate(member(2, ADMIN, MANAGE), member(1, Set.of(), Set.of()), CHANNEL));
    }

    @Test
    @SuppressWarnings("unchecked")
    void writeRecheckUsesFreshMemberBypassingCache() {
        Member stale = member(42, ADMIN, MANAGE);          // cached: still administrator
        Member fresh = member(42, Set.of(), MANAGE);       // Discord: administrator revoked
        List<Object> calls = new ArrayList<>();
        CacheRestAction<Member> action = (CacheRestAction<Member>) Proxy.newProxyInstance(
                CacheRestAction.class.getClassLoader(), new Class<?>[] {CacheRestAction.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "useCache" -> { calls.add("useCache:" + args[0]); yield proxy; }
                    case "complete" -> { calls.add("complete"); yield fresh; }
                    default -> throw new UnsupportedOperationException(method.getName());
                });
        Guild guild = (Guild) Proxy.newProxyInstance(Guild.class.getClassLoader(), new Class<?>[] {Guild.class},
                (proxy, method, args) -> {
                    if (method.getName().equals("retrieveMemberById") && args[0] instanceof Long id) {
                        calls.add("retrieve:" + id);
                        return action;
                    }
                    throw new UnsupportedOperationException(method.getName());
                });

        Member refreshed = AutoSetupCommand.refreshActor(guild, stale);

        assertSame(fresh, refreshed);
        assertEquals(List.of("retrieve:42", "useCache:false", "complete"), calls);
        assertEquals(AutoSetupCommand.ApplyGate.ACTOR_NOT_ADMINISTRATOR,
                AutoSetupCommand.applyGate(refreshed, member(1, Set.of(), MANAGE), CHANNEL));
    }

    @Test
    void discordPermissionRejectionsAreRecognised() {
        Response failed = new Response(new Exception("simulated"), Set.of());
        assertTrue(AutoSetupCommand.isPermissionDenied(
                ErrorResponseException.create(ErrorResponse.MISSING_PERMISSIONS, failed)));
        assertTrue(AutoSetupCommand.isPermissionDenied(
                ErrorResponseException.create(ErrorResponse.MISSING_ACCESS, failed)));
        assertTrue(AutoSetupCommand.isPermissionDenied(new PermissionException("local check")));
        assertTrue(AutoSetupCommand.isPermissionDenied(new CompletionException(new PermissionException("x"))));
        assertFalse(AutoSetupCommand.isPermissionDenied(
                ErrorResponseException.create(ErrorResponse.UNKNOWN_CHANNEL, failed)));
        assertFalse(AutoSetupCommand.isPermissionDenied(new IllegalStateException("boom")));
    }

    @Test
    void permissionDeniedGuidanceExplainsDiscordLimitationAndLists() {
        String guidance = AutoSetupCommand.permissionDeniedGuidance(
                List.of(Permission.MESSAGE_EMBED_LINKS, Permission.MESSAGE_HISTORY));
        assertTrue(guidance.contains("403"));
        assertTrue(guidance.contains("持っていない権限"));
        assertTrue(guidance.contains(Permission.MESSAGE_EMBED_LINKS.getName()));
        assertTrue(guidance.contains(Permission.MESSAGE_HISTORY.getName()));
        assertTrue(guidance.length() < 1900);
    }

    @Test
    void debugAndAutoSetupCheckTheSameChannelPermissions() {
        assertSame(SetupAudit.CHANNEL_REQUIRED, DebugCommand.POSTING);
        assertTrue(SetupAudit.CHANNEL_REQUIRED.contains(Permission.MESSAGE_HISTORY));
        assertEquals(List.of(Permission.VIEW_CHANNEL, Permission.MESSAGE_SEND,
                Permission.MESSAGE_EMBED_LINKS, Permission.MESSAGE_HISTORY), SetupAudit.CHANNEL_REQUIRED);
        // Anything reported as missing by both commands can be auto-granted.
        assertTrue(SetupAudit.AUTO_GRANTABLE.containsAll(SetupAudit.CHANNEL_REQUIRED));
        assertFalse(SetupAudit.AUTO_GRANTABLE.contains(Permission.ADMINISTRATOR));
        assertFalse(SetupAudit.AUTO_GRANTABLE.contains(Permission.MANAGE_PERMISSIONS));
    }

    @Test
    void missingHistoryIsReportedByTheSharedAudit() {
        Member bot = member(1, Set.of(), EnumSet.of(
                Permission.VIEW_CHANNEL, Permission.MESSAGE_SEND, Permission.MESSAGE_EMBED_LINKS));
        assertEquals(List.of(Permission.MESSAGE_HISTORY),
                SetupAudit.missing(bot, CHANNEL, SetupAudit.CHANNEL_REQUIRED));
    }

    @Test
    void concurrencyCapIsUnchanged() {
        assertEquals(8, AutoSetupCommand.MAX_CONCURRENT_AUDITS);
        assertTrue(AutoSetupCommand.AUDIT_TIMEOUT.toSeconds() > 0);
    }
}
