package dev.digitaldragon.interfaces.discord;

import com.beust.jcommander.ParameterException;
import dev.digitaldragon.WikiBot;
import dev.digitaldragon.interfaces.irc.IRCClient;
import dev.digitaldragon.jobs.Job;
import dev.digitaldragon.jobs.JobLaunchException;
import dev.digitaldragon.jobs.JobManager;
import dev.digitaldragon.jobs.JobMeta;
import dev.digitaldragon.jobs.dokuwiki.DokuWikiDumperArgs;
import dev.digitaldragon.jobs.dokuwiki.DokuWikiDumperJob;
import dev.digitaldragon.jobs.mediawiki.WikiTeam3Args;
import dev.digitaldragon.jobs.mediawiki.WikiTeam3Job;
import dev.digitaldragon.jobs.pukiwiki.PukiWikiDumperArgs;
import dev.digitaldragon.jobs.pukiwiki.PukiWikiDumperJob;
import net.dv8tion.jda.api.events.interaction.command.SlashCommandInteractionEvent;
import net.dv8tion.jda.api.hooks.ListenerAdapter;
import net.dv8tion.jda.api.interactions.commands.OptionMapping;
import net.dv8tion.jda.api.interactions.commands.OptionType;
import org.jetbrains.annotations.NotNull;

import java.text.ParseException;
import java.util.ArrayList;
import java.util.List;

public class DiscordCommandListener extends ListenerAdapter {

    @Override
    public void onSlashCommandInteraction(@NotNull SlashCommandInteractionEvent event) {
        boolean permitted = false;
        if (!event.getName().equals("status")) {
            permitted = WikiBot.getDiscordClient().userHasPermission(event.getUser());

            if (!permitted) {
                event.reply("You do not have permission to use this command!").setEphemeral(true).queue();
                return;
            }

        }

        if (event.getName().equals("status") || event.getName().equals("abort")) {
            onStatusOrAbortSlashCommandInteraction(event);
            return;
        }

        if (event.getName().equals("poke_irc")) {
            onPokeSlashCommandInteraction(event);
            return;
        }


        try {
            JobMeta meta = new JobMeta(event.getUser().getName(), JobMeta.JobPlatform.DISCORD);
            meta.setDiscordUserId(event.getUser().getId());

            String[] args = getArgsFromOptions(event);

            Job job = null;
            switch (event.getName()) {
                case "mediawiki_dump" -> job = new WikiTeam3Job(new WikiTeam3Args(args, meta), meta);
                case "dokuwiki_dump" -> job = new DokuWikiDumperJob(new DokuWikiDumperArgs(args, meta), meta);
                case "pukiwiki_archive" -> job = new PukiWikiDumperJob(new PukiWikiDumperArgs(args, meta), meta);
            }
            assert job != null;
            JobManager.submit(job);
            WikiBot.getDiscordClient().getJobListener().setJobChannel(job.getId(), event.getChannel());

            event.reply("Done! Running job `" + job.getId() + "`. I will notify you when it updates. Use `/status` with the job ID or use the `Info` button to manually check the job.")
                    .addEmbeds(DiscordClient.getStatusEmbed(job).build())
                    .addActionRow(DiscordClient.getJobActionRow(job))
                    .setEphemeral(false).queue();
        } catch (JobLaunchException e) {
            event.reply(e.getMessage()).setEphemeral(true).queue();
        } catch (ParseException | ParameterException e) {
            event.reply("Invalid parameters or options! Hint: make sure that your --explain is in quotes if it has more than one word. (-e \"no coverage\")").setEphemeral(true).queue();
        }

    }

    public void onPokeSlashCommandInteraction(@NotNull SlashCommandInteractionEvent event) {
        if (!WikiBot.getConfig().getIrcConfig().isEnabled()) {
            event.reply("IRC module is disabled!").setEphemeral(true).queue();
            return;
        }

        IRCClient.reconnect();
        event.reply("Told the IRC module to reconnect.").setEphemeral(true).queue();
    }

    public void onStatusOrAbortSlashCommandInteraction(@NotNull SlashCommandInteractionEvent event) {
        OptionMapping jobOption = event.getOption("job");
        if (jobOption == null) {
            event.reply("No job ID provided!").setEphemeral(true).queue();
            return;
        }
        String jobId = jobOption.getAsString();
        Job job = JobManager.get(jobId);
        if (job == null) {
            event.reply("Job not found!").setEphemeral(true).queue();
            return;
        }
        String message = "";
        if (event.getName().equals("abort")) {
            message = JobManager.abort(job.getId()) ? "Job aborted!" : "Failed to abort job!";
        }


        event.reply(message)
                .addEmbeds(DiscordClient.getStatusEmbed(job).build())
                .addActionRow(DiscordClient.getJobActionRow(job))
                .setEphemeral(true).queue();
    }


    private String[] getArgsFromOptions(SlashCommandInteractionEvent event) {
        System.out.println("getting args from options");
        List<String> opts = new ArrayList<>();
        for (var option : event.getOptions()) {
            System.out.println(option.getName() + " " + option.getType() + " " + option.getAsString());
            String name = option.getName();
            if (name.equals("ignore-disposition-missing")) name = "ignore-disposition-header-missing";

            if (option.getName().equals("extra-args")) {
                String unsplit = option.getAsString();
                if (!unsplit.contains("\"")) //hack to make single quotes work lol
                    unsplit = unsplit.replace("'", "\"");
                unsplit = unsplit.replace("”", "\"");
                unsplit = unsplit.replace("“", "\"");

                String[] split = unsplit.split(" (?=([^\"]*\"[^\"]*\")*[^\"]*$)");
                opts.addAll(List.of(split));
                continue;
            }

            opts.add("--" + name);
            if (option.getType() == OptionType.BOOLEAN)
                continue;
            opts.add(option.getAsString());


        }
        return opts.toArray(new String[0]);
    }


}
