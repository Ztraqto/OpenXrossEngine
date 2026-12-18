package com.ztraqto.openxross.api.setup;

import net.dv8tion.jda.api.Permission;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class SetupRequirementTest {
    @Test void distinguishesGuildAndChannelPermissions() {
        assertEquals(0, SetupRequirement.guild(Permission.MANAGE_SERVER, "Configure server").channelId());
        assertEquals(42, SetupRequirement.channel(42, Permission.MESSAGE_SEND, "Post updates").channelId());
        assertThrows(IllegalArgumentException.class,
                () -> SetupRequirement.channel(42, Permission.MANAGE_SERVER, "Invalid override"));
        assertThrows(IllegalArgumentException.class,
                () -> SetupRequirement.channel(0, Permission.MESSAGE_SEND, "Unknown channel"));
    }
}
