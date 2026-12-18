package com.ztraqto.openxross.api.command;

import net.dv8tion.jda.api.events.interaction.component.ButtonInteractionEvent;

/**
 * Optional plugin-provided replacement for the engine's built-in setup command.
 *
 * <p>Implement this on a registered slash command to have the engine route setup
 * entry points to the plugin's guide and hide the legacy {@code /auto} command.</p>
 */
public interface SetupGuide {
    /** Returns the localized Discord command mention to use when redirecting legacy interactions. */
    String setupCommandMention();

    /** Returns the setup button label for the given Discord locale language tag. */
    String setupGuideLabel(String locale);

    /** Returns the setup section description for the given Discord locale language tag. */
    String setupGuideDescription(String locale);

    /** Opens the plugin-provided setup guide in response to the help-home button. */
    void openSetupGuide(ButtonInteractionEvent event);
}
