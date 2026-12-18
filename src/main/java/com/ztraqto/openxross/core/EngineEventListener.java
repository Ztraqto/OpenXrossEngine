package com.ztraqto.openxross.core;

import net.dv8tion.jda.api.events.interaction.command.SlashCommandInteractionEvent;
import net.dv8tion.jda.api.events.interaction.component.ButtonInteractionEvent;
import net.dv8tion.jda.api.hooks.ListenerAdapter;
import com.ztraqto.openxross.XrossEngine;
import com.ztraqto.openxross.service.CommandService;
import com.ztraqto.openxross.service.LocaleService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;


public class EngineEventListener extends ListenerAdapter {

    private static final Logger logger = LoggerFactory.getLogger(EngineEventListener.class);
    private final XrossEngine engine;

    private String systemText(long guildId, long userId, String key, String fallback) {
        if (engine.getServiceManager() == null) return fallback;
        LocaleService locale = engine.getServiceManager().getService(LocaleService.class);
        if (locale == null) return fallback;
        String translated = locale.getSystemText(guildId, userId, key);
        return key.equals(translated) ? fallback : translated;
    }

    // 遅延取得用キャッシュ
    private CommandService commandService;

    public EngineEventListener(XrossEngine engine) {
        this.engine = engine;
    }

    private CommandService getCommandService() {
        if (commandService == null) {
            commandService = engine.getServiceManager().getService(CommandService.class);
        }
        return commandService;
    }


    @Override
    public void onSlashCommandInteraction(SlashCommandInteractionEvent event) {
        if (getCommandService() != null) {
            getCommandService().dispatch(event);
        } else {
            event.reply(systemText(event.getGuild() == null ? 0L : event.getGuild().getIdLong(),
                    event.getUser().getIdLong(), "error.starting", "Botを起動中です。少し待って再実行してください。"))
                    .setEphemeral(true).queue();
        }
    }

    @Override
    public void onButtonInteraction(ButtonInteractionEvent event) {
        if (!event.getComponentId().startsWith("xpa:")) return;
        // Compatibility feedback for stale approval messages created by <= 1.5.x.
        event.reply(systemText(event.getGuild() == null ? 0L : event.getGuild().getIdLong(),
                event.getUser().getIdLong(), "legacy.plugin-approval-removed",
                "プラグインの承認操作は廃止されました。設定済みディレクトリ内のプラグインは信頼済みとして読み込まれます。"))
                .setEphemeral(true)
                .queue();
    }
}
