package com.ztraqto.openxross.service;

import com.ztraqto.openxross.api.command.CommandContext;
import com.ztraqto.openxross.api.command.SetupGuide;
import com.ztraqto.openxross.api.command.SlashCommand;
import net.dv8tion.jda.api.JDA;
import net.dv8tion.jda.api.events.interaction.command.SlashCommandInteractionEvent;
import net.dv8tion.jda.api.interactions.commands.SlashCommandInteraction;
import net.dv8tion.jda.api.requests.restaction.interactions.ReplyCallbackAction;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CommandServiceSetupGuideTest {
    @Test
    void legacyAutoRemainsAvailableWhenNoSetupGuideIsRegistered() {
        CommandService service = new CommandService(null, null);
        service.register(null, new CountingCommand("auto", new AtomicInteger()));

        assertTrue(service.setupGuide().isEmpty());
        assertTrue(service.globalCommandSnapshot().stream().anyMatch(command -> command.getName().equals("auto")));
        assertTrue(service.getCommandCatalog(0L).stream().anyMatch(command -> command.name().equals("auto")));
    }

    @Test
    void guideRegistrationHidesAutoFromSyncAndCatalogSnapshots() {
        CommandService service = new CommandService(null, null);
        AtomicBoolean autoWasVisibleInLatestSyncSnapshot = new AtomicBoolean();
        service.setCommandSetListener(() -> autoWasVisibleInLatestSyncSnapshot.set(
                service.globalCommandSnapshot().stream().anyMatch(command -> command.getName().equals("auto"))));
        service.register(null, new CountingCommand("auto", new AtomicInteger()));
        assertTrue(autoWasVisibleInLatestSyncSnapshot.get());

        SimpleSetupGuide guide = new SimpleSetupGuide();
        service.register(null, guide);

        assertTrue(service.setupGuide().orElseThrow() == guide);
        assertFalse(autoWasVisibleInLatestSyncSnapshot.get(), "the command-set listener must observe the filtered sync snapshot");
        assertFalse(service.globalCommandSnapshot().stream().anyMatch(command -> command.getName().equals("auto")));
        assertFalse(service.getCommandCatalog(0L).stream().anyMatch(command -> command.name().equals("auto")));
        assertTrue(service.getCommandCatalogEntry("auto", 0L, 1L).isEmpty());
        assertTrue(service.globalCommandSnapshot().stream().anyMatch(command -> command.getName().equals("setup-guide")));
    }

    @Test
    void cachedAutoInvocationOnlyRepliesWithGuideMention() {
        CommandService service = new CommandService(null, null);
        AtomicInteger legacyExecutions = new AtomicInteger();
        service.register(null, new CountingCommand("auto", legacyExecutions));
        service.register(null, new SimpleSetupGuide());
        CapturedReply reply = new CapturedReply();

        service.dispatch(new SlashCommandInteractionEvent(jda(), 1L, interaction(reply)));

        assertEquals(0, legacyExecutions.get());
        assertEquals(1, reply.queueCalls);
        assertTrue(reply.ephemeral);
        assertTrue(reply.content.contains("</setup-guide:123456789012345678>"));
    }

    private static final class CountingCommand extends SlashCommand {
        private final AtomicInteger executions;

        private CountingCommand(String name, AtomicInteger executions) {
            super(name, "test command");
            this.executions = executions;
        }

        @Override
        public void execute(CommandContext context) {
            executions.incrementAndGet();
        }
    }

    private static final class SimpleSetupGuide extends SlashCommand implements SetupGuide {
        private SimpleSetupGuide() {
            super("setup-guide", "setup guide");
        }

        @Override
        public void execute(CommandContext context) { }

        @Override
        public String setupCommandMention() {
            return "</setup-guide:123456789012345678>";
        }

        @Override
        public String setupGuideLabel(String locale) {
            return "Setup guide";
        }

        @Override
        public String setupGuideDescription(String locale) {
            return "Follow the setup guide.";
        }

        @Override
        public void openSetupGuide(net.dv8tion.jda.api.events.interaction.component.ButtonInteractionEvent event) { }
    }

    private static SlashCommandInteraction interaction(CapturedReply reply) {
        return proxy(SlashCommandInteraction.class, (method, args) -> switch (method.getName()) {
            case "getName" -> "auto";
            case "reply", "deferReply" -> replyAction(reply);
            case "getTypeRaw" -> 2;
            case "isAcknowledged" -> false;
            default -> defaultValue(method.getReturnType());
        });
    }

    private static ReplyCallbackAction replyAction(CapturedReply reply) {
        ReplyCallbackAction[] action = new ReplyCallbackAction[1];
        action[0] = (ReplyCallbackAction) Proxy.newProxyInstance(
                ReplyCallbackAction.class.getClassLoader(),
                new Class<?>[]{ReplyCallbackAction.class},
                (ignored, method, args) -> switch (method.getName()) {
            case "setContent" -> {
                reply.content = String.valueOf(args[0]);
                yield action[0];
            }
            case "setEphemeral" -> {
                reply.ephemeral = Boolean.TRUE.equals(args[0]);
                yield action[0];
            }
            case "queue" -> {
                reply.queueCalls++;
                yield null;
            }
            default -> method.getReturnType().isInstance(action[0])
                    ? action[0]
                    : defaultValue(method.getReturnType());
        });
        return action[0];
    }

    private static JDA jda() {
        return proxy(JDA.class, (method, args) -> defaultValue(method.getReturnType()));
    }

    @FunctionalInterface
    private interface ProxyCall {
        Object invoke(java.lang.reflect.Method method, Object[] args);
    }

    @SuppressWarnings("unchecked")
    private static <T> T proxy(Class<T> type, ProxyCall call) {
        return (T) Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type},
                (ignored, method, args) -> call.invoke(method, args));
    }

    private static Object defaultValue(Class<?> type) {
        if (!type.isPrimitive() || type == void.class) return null;
        if (type == boolean.class) return false;
        if (type == byte.class) return (byte) 0;
        if (type == short.class) return (short) 0;
        if (type == int.class) return 0;
        if (type == long.class) return 0L;
        if (type == float.class) return 0F;
        if (type == double.class) return 0D;
        if (type == char.class) return '\0';
        return null;
    }

    private static final class CapturedReply {
        private String content = "";
        private int queueCalls;
        private boolean ephemeral;
    }
}
