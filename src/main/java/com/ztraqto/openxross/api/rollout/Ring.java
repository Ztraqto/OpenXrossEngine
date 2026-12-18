package com.ztraqto.openxross.api.rollout;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Ring Rollout gate for a {@link com.ztraqto.openxross.api.command.SlashCommand} subclass.
 *
 * <p>The command runs only where the interaction's resolved ring is at or before
 * {@link #value()} in the plugin's ring order (index 0 is the most advanced ring). With a
 * {@link #feature()} the live policy decides instead and {@link #value()} becomes that
 * feature's default rollout. The owning plugin must call
 * {@code defineRingRollout(...)} before registering the command; an unknown ring name fails
 * the registration.</p>
 *
 * @since 1.9.0
 */
@Documented
@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.TYPE)
public @interface Ring {
    /** Ring name as registered by the plugin, e.g. {@code "Preview"}. */
    String value();

    /** Optional feature id whose live value gates the command. */
    String feature() default "";
}
