package com.ztraqto.openxross.core.command;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.util.concurrent.CompletionException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class ApplySettingsCommandTest {

    private Logger logger;
    private Level previousLevel;
    private ListAppender<ILoggingEvent> appender;

    @BeforeEach
    void captureLogs() {
        logger = (Logger) LoggerFactory.getLogger(ApplySettingsCommand.class);
        previousLevel = logger.getLevel();
        logger.setLevel(Level.DEBUG);
        appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
    }

    @AfterEach
    void releaseLogs() {
        logger.detachAppender(appender);
        logger.setLevel(previousLevel);
    }

    private static String translate(String key) {
        return "tr:" + key;
    }

    @Test
    void userInputErrorsGetSpecificMessageAndDebugLogOnly() {
        for (ApplyInputException.Reason reason : ApplyInputException.Reason.values()) {
            appender.list.clear();
            String message = ApplySettingsCommand.errorMessage(
                    ApplySettingsCommandTest::translate, new ApplyInputException(reason));
            assertEquals("tr:" + reason.messageKey(), message);
            assertFalse(appender.list.isEmpty());
            assertTrue(appender.list.stream().allMatch(event -> event.getLevel() == Level.DEBUG),
                    "user input must not be logged above DEBUG: " + reason);
        }
    }

    @Test
    void rejectedSettingsDoNotExposeUserInputThroughDebugLogs() {
        IllegalArgumentException cause = new IllegalArgumentException("Unknown setting: private-input");
        ApplyInputException rejection = new ApplyInputException(ApplyInputException.Reason.INVALID_CODE, cause);
        ApplySettingsCommand.errorMessage(ApplySettingsCommandTest::translate, new CompletionException(rejection));

        assertEquals(1, appender.list.size());
        ILoggingEvent event = appender.list.get(0);
        assertEquals(Level.DEBUG, event.getLevel());
        assertTrue(event.getFormattedMessage().contains("INVALID_CODE"));
        assertFalse(event.getFormattedMessage().contains("private-input"));
        assertNull(event.getThrowableProxy());
    }

    @Test
    void wrappedUserInputErrorIsStillRecognised() {
        String message = ApplySettingsCommand.errorMessage(ApplySettingsCommandTest::translate,
                new CompletionException(new ApplyInputException(ApplyInputException.Reason.FILE_TOO_LARGE)));
        assertEquals("tr:cmd.apply.error.file-too-large", message);
        assertTrue(appender.list.stream().noneMatch(event -> event.getLevel().isGreaterOrEqual(Level.WARN)));
    }

    @Test
    void internalErrorsKeepWarnWithStackAndGenericMessage() {
        IllegalStateException internal = new IllegalStateException("database down");
        String message = ApplySettingsCommand.errorMessage(ApplySettingsCommandTest::translate, internal);

        assertEquals("tr:error.internal", message);
        ILoggingEvent warn = appender.list.stream()
                .filter(event -> event.getLevel() == Level.WARN).findFirst().orElseThrow();
        assertNotNull(warn.getThrowableProxy(), "internal errors keep their stack trace");
        assertEquals(IllegalStateException.class.getName(), warn.getThrowableProxy().getClassName());
    }

    @Test
    void editorRejectionsBecomeInvalidCodeButOtherFailuresPropagate() {
        IllegalArgumentException expired = new IllegalArgumentException("Editor session has expired. Run /editor again.");
        ApplyInputException rejected = assertThrows(ApplyInputException.class,
                () -> ApplySettingsCommand.userInput(() -> { throw expired; }));
        assertEquals(ApplyInputException.Reason.INVALID_CODE, rejected.reason());
        assertSame(expired, rejected.getCause());

        IllegalStateException disabled = new IllegalStateException("Xross Editor is disabled.");
        assertSame(disabled, assertThrows(IllegalStateException.class,
                () -> ApplySettingsCommand.userInput(() -> { throw disabled; })));
        assertEquals("ok", ApplySettingsCommand.userInput(() -> "ok"));
    }

    @Test
    void oversizedFileIsTypedUserInputError() throws Exception {
        byte[] tooLarge = new byte[ApplySettingsCommand.MAX_APPLY_FILE_BYTES + 1];
        ApplyInputException error = assertThrows(ApplyInputException.class,
                () -> ApplySettingsCommand.readCode(new ByteArrayInputStream(tooLarge)));
        assertEquals(ApplyInputException.Reason.FILE_TOO_LARGE, error.reason());

        byte[] fits = "  code-value  ".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        assertEquals("code-value", ApplySettingsCommand.readCode(new ByteArrayInputStream(fits)));
    }

    @Test
    void acceptedFileNamesMatchLocalizedHint() {
        assertTrue(ApplySettingsCommand.isApplyFile("XrossApply.xrossa"));
        assertTrue(ApplySettingsCommand.isApplyFile("legacy.XE4A"));
        assertTrue(ApplySettingsCommand.isApplyFile("code.txt"));
        assertFalse(ApplySettingsCommand.isApplyFile("payload.exe"));
        assertFalse(ApplySettingsCommand.isApplyFile(null));
    }

    @Test
    void everyReasonHasEnglishAndJapaneseText() throws Exception {
        ObjectMapper mapper = new ObjectMapper();
        for (String language : new String[] {"en", "ja"}) {
            try (InputStream input = getClass().getResourceAsStream("/xross-lang/" + language + ".json")) {
                assertNotNull(input, language);
                JsonNode root = mapper.readTree(input);
                for (ApplyInputException.Reason reason : ApplyInputException.Reason.values()) {
                    assertTrue(root.path(reason.messageKey()).isTextual()
                                    && !root.path(reason.messageKey()).asText().isBlank(),
                            language + " is missing " + reason.messageKey());
                }
                assertTrue(root.path("error.internal").isTextual());
            }
        }
    }
}
