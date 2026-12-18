package com.ztraqto.openxross.api.assets;

import com.fasterxml.jackson.databind.JsonNode;
import com.ztraqto.openxross.api.command.*;
import com.ztraqto.openxross.api.plugin.BatonTasks;
import net.dv8tion.jda.api.EmbedBuilder;
import net.dv8tion.jda.api.entities.Message;
import net.dv8tion.jda.api.entities.MessageEmbed;
import net.dv8tion.jda.api.components.actionrow.ActionRow;
import net.dv8tion.jda.api.components.buttons.Button;
import net.dv8tion.jda.api.interactions.commands.OptionType;
import net.dv8tion.jda.api.interactions.commands.build.*;
import net.dv8tion.jda.api.utils.messages.*;
import java.net.URI;
import java.util.*;

/** Explicit, side-effect-free compilation to JDA builders. Sending/registration remains opt-in. */
public final class DiscordAssetAdapter {
    private final CommonAssets assets;
    public DiscordAssetAdapter(CommonAssets assets){this.assets=Objects.requireNonNull(assets).copy();}
    private JsonNode data(String id,String type){JsonNode a=assets.executableAsset(id);if(!a.path("type").asText().equals(type)||a.path("typeVersion").asInt()!=1)throw new IllegalArgumentException("Asset type mismatch");return a.get("data");}
    private static String string(JsonNode d,String key,int max){String s=d.path(key).asText("");if(s.length()>max)throw new IllegalArgumentException("Discord UTF-16 length: "+key);return s;}
    private static String url(JsonNode d,String key){String s=d.path(key).asText(null);if(s==null)return null;try{URI u=URI.create(s);if(!Set.of("https","http").contains(u.getScheme())||u.getHost()==null||u.getUserInfo()!=null)throw new IllegalArgumentException();}catch(RuntimeException e){throw new IllegalArgumentException("Invalid HTTP URL: "+key);}return s;}
    public MessageEmbed embed(String id){
        JsonNode d=data(id,"discord.embed");EmbedBuilder b=new EmbedBuilder();
        if(d.has("title"))b.setTitle(string(d,"title",256),url(d,"url"));
        if(d.has("description"))b.setDescription(string(d,"description",4096));
        if(d.has("color"))b.setColor(d.get("color").asInt());
        if(d.has("image"))b.setImage(url(d,"image"));if(d.has("thumbnail"))b.setThumbnail(url(d,"thumbnail"));
        if(d.has("footer")){JsonNode f=d.get("footer");b.setFooter(string(f,"text",2048),url(f,"iconUrl"));}
        if(d.has("author")){JsonNode a=d.get("author");b.setAuthor(string(a,"name",256),url(a,"url"),url(a,"iconUrl"));}
        for(JsonNode f:d.path("fields")){String n=string(f,"name",256),v=string(f,"value",1024);if(n.isBlank()||v.isBlank())throw new IllegalArgumentException("Empty Embed field");b.addField(n,v,f.path("inline").asBoolean(false));}
        if(b.isEmpty()||b.length()>6000)throw new IllegalArgumentException("Empty/oversized Embed");return b.build();
    }
    public List<ActionRow> components(String id){
        JsonNode d=data(id,"discord.components");List<ActionRow> rows=new ArrayList<>();Set<String> ids=new HashSet<>();
        for(JsonNode row:d.get("rows")){if(row.isEmpty())throw new IllegalArgumentException("Empty action row");List<Button> buttons=new ArrayList<>();for(JsonNode item:row){
            String label=string(item,"label",80),style=item.get("style").asText();if(label.isBlank())throw new IllegalArgumentException("Empty button label");Button button;
            if(style.equals("link")){if(item.has("id"))throw new IllegalArgumentException("Link button has custom id");button=Button.link(Objects.requireNonNull(url(item,"url")),label);}
            else{String key=string(item,"id",100);if(key.isBlank()||!ids.add(key)||item.has("url"))throw new IllegalArgumentException("Invalid button id/url");button=switch(style){case "primary"->Button.primary(key,label);case "secondary"->Button.secondary(key,label);case "success"->Button.success(key,label);case "danger"->Button.danger(key,label);default->throw new IllegalArgumentException("Unsupported button style");};}
            buttons.add(button.withDisabled(item.path("disabled").asBoolean(false)));
        }rows.add(ActionRow.of(buttons));}return List.copyOf(rows);
    }
    private String reference(String source,String target,String expected){
        CommonAssets.id(target);JsonNode a=assets.executableAsset(source);boolean declared=false;for(JsonNode r:a.get("references"))if(r.asText().equals(target))declared=true;
        if(!declared)throw new IllegalArgumentException("Undeclared reference");data(target,expected);return target;
    }
    public MessageCreateData message(String id){
        JsonNode d=data(id,"discord.message");MessageCreateBuilder b=new MessageCreateBuilder().mentionRepliedUser(false).setAllowedMentions(EnumSet.noneOf(Message.MentionType.class));
        if(d.has("content"))b.setContent(string(d,"content",2000));int chars=0;
        for(JsonNode e:d.path("embeds")){MessageEmbed embed=embed(reference(id,e.asText(),"discord.embed"));chars+=embed.getLength();b.addEmbeds(embed);}
        if(chars>6000)throw new IllegalArgumentException("Combined Embed length exceeds 6000");
        if(d.has("components"))b.setComponents(components(reference(id,d.get("components").asText(),"discord.components")));
        return b.build();
    }
    private static String name(JsonNode d){String n=d.path("name").asText();if(!n.matches("[a-z0-9_-]{1,32}"))throw new IllegalArgumentException("Invalid portable command name");return n;}
    public SlashCommandData commandDefinition(String id){
        JsonNode d=data(id,"discord.command");String description=string(d,"description",100);if(description.isBlank())throw new IllegalArgumentException("Empty description");SlashCommandData out=Commands.slash(name(d),description).setContexts(net.dv8tion.jda.api.interactions.InteractionContextType.GUILD).setIntegrationTypes(net.dv8tion.jda.api.interactions.IntegrationType.GUILD_INSTALL);Set<String> names=new HashSet<>();boolean optional=false;
        for(JsonNode o:d.path("options")){String n=name(o),desc=string(o,"description",100);if(desc.isBlank()||!names.add(n))throw new IllegalArgumentException("Invalid option");boolean required=o.path("required").asBoolean(false);if(optional&&required)throw new IllegalArgumentException("Required option follows optional");optional|=!required;
            OptionType type=switch(o.get("type").asText()){case "string"->OptionType.STRING;case "integer"->OptionType.INTEGER;case "boolean"->OptionType.BOOLEAN;case "user"->OptionType.USER;case "channel"->OptionType.CHANNEL;case "role"->OptionType.ROLE;case "number"->OptionType.NUMBER;default->throw new IllegalArgumentException("Unsupported option");};out.addOptions(new OptionData(type,n,desc,required));}
        reference(id,d.get("reply").asText(),"discord.message");return out;
    }
    /** Explicitly pass this command to the existing plugin command registration API. */
    public SlashCommand command(String id){
        SlashCommandData definition=commandDefinition(id);JsonNode d=data(id,"discord.command");String reply=reference(id,d.get("reply").asText(),"discord.message");boolean ephemeral=d.path("ephemeral").asBoolean(false);MessageCreateData prepared=message(reply);
        return new SlashCommand(definition.getName(),definition.getDescription()){
            {for(OptionData o:definition.getOptions())addOption(o);}
            @Override public Set<net.dv8tion.jda.api.interactions.InteractionContextType> getInteractionContexts(){return Set.of(net.dv8tion.jda.api.interactions.InteractionContextType.GUILD);}
            @Override public Set<net.dv8tion.jda.api.interactions.IntegrationType> getIntegrationTypes(){return Set.of(net.dv8tion.jda.api.interactions.IntegrationType.GUILD_INSTALL);}
            @Override public void execute(CommandContext context){BatonTasks.queue(context.getEvent().reply(prepared).setEphemeral(ephemeral));}
        };
    }
}
