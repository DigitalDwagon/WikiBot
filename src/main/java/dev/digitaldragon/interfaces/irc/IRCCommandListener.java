package dev.digitaldragon.interfaces.irc;

import com.beust.jcommander.ParameterException;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import dev.digitaldragon.WikiBot;
import dev.digitaldragon.interfaces.UserErrorException;
import dev.digitaldragon.interfaces.generic.AbortHelper;
import dev.digitaldragon.interfaces.generic.Command;
import dev.digitaldragon.interfaces.generic.StatusHelper;
import dev.digitaldragon.jobs.*;
import dev.digitaldragon.jobs.dokuwiki.DokuWikiDumperJob;
import dev.digitaldragon.jobs.mediawiki.WikiTeam3Job;
import dev.digitaldragon.jobs.pukiwiki.PukiWikiDumperJob;
import dev.digitaldragon.jobs.queues.Queue;
import io.sentry.Sentry;
import io.sentry.protocol.SentryId;
import net.engio.mbassy.listener.Handler;
import org.kitteh.irc.client.library.element.Channel;
import org.kitteh.irc.client.library.element.User;
import org.kitteh.irc.client.library.element.mode.ChannelUserMode;
import org.kitteh.irc.client.library.event.channel.ChannelMessageEvent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.File;
import java.io.IOException;
import java.net.MalformedURLException;
import java.net.URI;
import java.net.URLEncoder;
import java.nio.file.Files;
import java.text.ParseException;
import java.util.*;

public class IRCCommandListener {
    private static final Logger logger = LoggerFactory.getLogger(IRCCommandListener.class);

    private boolean submissionsEnabled = true;

    @Handler
    public void onMessage(ChannelMessageEvent event) {
        if (!event.getMessage().startsWith("!")) return;

        Channel channel = event.getChannel();
        User user = event.getActor();
        String nick = user.getNick();
        String rawMessage = event.getMessage();
        String[] parts = rawMessage.split(" ", 2);
        if (parts[0].length() < 2) return;
        String command = parts[0].substring(1).trim();
        String message = (parts.length > 1 && !parts[1].isBlank()) ? parts[1].trim() : null;

        Map<String, Runnable> commands = new HashMap<>();
        Map<String, String> aliases = new HashMap<>();
        // !bulk has its own listener for now, so skipped here.

        // --- Non-job specific commands ---
        commands.put("help", () -> {
            channel.sendMessage(nick + ": https://wiki.archiveteam.org/index.php/Wikibot");
        });

        commands.put("check", () -> {
            String reply;
            try {
                reply = URLEncoder.encode(URI.create(message).toURL().getHost());
            } catch (MalformedURLException|java.lang.IllegalArgumentException ex) {
                reply = URLEncoder.encode(message);
            }
            String url = "https://archive.org/search?query=originalurl%3A%28%2A" + reply + "%2A%29";
            channel.sendMessage(nick + ": " + url);
        });

        commands.put("pause", () -> {
            if (!isOped(event.getChannel(), event.getActor())) {
                channel.sendMessage(nick + ": You don't have permission to do that! Please ask an op.");
                return;
            }

            submissionsEnabled = !submissionsEnabled;
            channel.sendMessage(nick + ": Submissions are now " + (submissionsEnabled ? "enabled." : "disabled."));
        });

        commands.put("setqueue", () -> {
            if (!isVoiced(event.getChannel(), event.getActor())) {
                channel.sendMessage(nick + ": You don't have permission to do that! Please ask an opped or voiced user to do this for you.");
                return;
            }
            List<String> args = message != null ? Command.shellSplit(message) : new ArrayList<>();
            if (args.size() != 3) {
                channel.sendMessage(nick + ": Invalid arguments! Usage: !setqueue <queue> <concurrency> <priority>");
                return;
            }
            String queueName = args.get(0);

            int concurrency;
            try {
                concurrency = Integer.parseInt(args.get(1));
            } catch (NumberFormatException e) {
                channel.sendMessage(nick + ": Invalid concurrency \"" + args.get(1) + "\"");
                return;
            }

            int priority;
            try {
                priority = Integer.parseInt(args.get(2));
            } catch (NumberFormatException e) {
                channel.sendMessage(nick + ": Invalid priority \"" + args.get(1) + "\"");
                return;
            }

            try {
                Queue queue = new Queue(queueName, concurrency, priority);
                WikiBot.getQueueManager().addOrChangeQueue(queue);

                channel.sendMessage(String.format("%s: Set queue %s to max concurrency: %s, priority: %s", nick, queue.getName(), concurrency, priority));
            } catch (Exception e) {
                SentryId eventId = Sentry.captureException(e);
                channel.sendMessage(nick + ": Something went wrong. (" + e.getClass().getName() + " " + eventId + ")");
                logger.error("Exception while running !setqueue", e);
            }
        });

        commands.put("savedb", () -> {
            if (!isOped(event.getChannel(), event.getActor())) {
                channel.sendMessage(nick + ": You don't have permission to do that! Please ask an op.");
                return;
            }
            JobManager.getJobs().forEach((job) -> WikiBot.getSqliteManager().saveJob(job));
            channel.sendMessage(nick + ": Done");
        });

        commands.put("getqueue", () -> {
            Queue queue = WikiBot.getQueueManager().getQueue(message);
            if (queue == null) {
               channel.sendMessage(nick + ": Queue does not exist");
               return;
            }

            channel.sendMessage(String.format("%s: Queue %s - max concurrency: %s, priority: %s", nick, message, queue.getConcurrency(), queue.getPriority()));
        });

        commands.put("movejob", () -> {
            try {
                checkUserPermissions(channel, event.getActor(), false);
            } catch (UserErrorException e) {
                channel.sendMessage(nick + ": " + e.getMessage());
                return;
            }
            List<String> args = Command.shellSplit(message);
            if (args.size() != 2) {
                channel.sendMessage(nick + ": Invalid arguments! Usage: !movejob <job id> <queue>");
                return;
            }
            String jobId = args.get(0);
            String queue = args.get(1);
            Job job = JobManager.get(jobId);
            if (job == null) {
                channel.sendMessage(nick + ": Couldn't find job " + jobId);
                return;
            }
            job.getMeta().setQueue(queue);
            JobManager.launchJobs();
            channel.sendMessage(String.format("%s: Moved job %s to queue %s", nick, jobId, queue));
        });

        commands.put("df", () -> {
           File file = new File("jobs");
           long freeSpace = file.getFreeSpace() / (1024 * 1024 * 1024); // GiB
           long totalSpace = file.getTotalSpace() / (1024 * 1024 * 1024); // GiB

            channel.sendMessage(String.format("%s: %sG free (of %sG)", nick, freeSpace, totalSpace));
        });

        // --- Job-specific commands ---
        commands.put("status", () -> {
            String reply = StatusHelper.getStatus(message);
            channel.sendMessage(nick + ": " + reply);
        });

        commands.put("abort", () -> {
            try {
                checkUserPermissions(channel, event.getActor(), false);
            } catch (UserErrorException e) {
                channel.sendMessage(nick + ": " + e.getMessage());
                return;
            }

            if (message == null) {
                channel.sendMessage(nick + ": Not enough arguments!");
                return;
            }

            String reply = AbortHelper.abortJob(message);
            if (reply != null)
                channel.sendMessage(nick + ": " + reply);
        });


        commands.put("explain", () -> {
            if (message == null) {
                channel.sendMessage(nick + ": Incomplete command. Usage: !explain <job ID> [new explanation]");
                return;
            }

            String[] split = message.split(" ", 2);
            String jobId = split[0];

            Job job = JobManager.get(jobId);
            if (job == null) {
                channel.sendMessage(nick + ": Job " + jobId + " does not exist!");
                return;
            }
            JobMeta meta = job.getMeta();


            if (split.length < 2) {
                if (meta.getExplain().isPresent()) {
                    channel.sendMessage(String.format("%s: Explanation for job %s is \"%s\"", nick, jobId, meta.getExplain().get()));
                } else {
                    channel.sendMessage(String.format("%s: Job %s has no explanation set.", nick, jobId));
                }
                return;
            }

            try {
                checkUserPermissions(channel, event.getActor(), false);
            } catch (UserErrorException e) {
                channel.sendMessage(nick + ": " + e.getMessage());
                return;
            }

            meta.setExplain(split[1]);
            channel.sendMessage(String.format("%s: Updated explanation for job %s", nick, jobId));
        });
        aliases.put("e", "explain");

        commands.put("mw", () -> {
            try {
                checkUserPermissions(channel, user, true);
                JobMeta meta = new JobMeta(user.getNick(), JobMeta.JobPlatform.IRC);

                Job job = null;
                switch (command) {
                    case "mediawikisingle", "mw" -> job = new WikiTeam3Job(message, meta);
                    case "dokusingle", "dw" -> job = new DokuWikiDumperJob(message, meta);
                    case "pukisingle", "pw" -> job = new PukiWikiDumperJob(message, meta);
                }
                assert job != null;

                JobManager.submit(job);
            } catch (UserErrorException | JobLaunchException e) {
                channel.sendMessage(user.getNick() + ": " + e.getMessage());
            } catch (ParseException | ParameterException e) {
                channel.sendMessage(user.getNick() + ": Invalid parameters or options! Hint: make sure that your --explain is in quotes if it has more than one word. (-e \"no coverage\")");
            }
        });
        aliases.put("mediawikisingle", "mw");
        aliases.put("dokusingle", "mw");
        aliases.put("dw", "mw");
        aliases.put("pukisingle", "mw");
        aliases.put("pw", "mw");

        commands.put("reupload", () -> {
            try {
                checkUserPermissions(channel, user, true);
            } catch (UserErrorException e) {
                channel.sendMessage(user.getNick() + ": " + e.getMessage());
                return;
            }

            if (message == null || message.isBlank()) {
                channel.sendMessage(user.getNick() + ": Incomplete command. Usage: !reupload <job ID>");
                return;
            }

            Job job = new ReuploadJob(nick, UUID.randomUUID().toString(), message);
            JobManager.submit(job);
        });

        commands.put("delay", () -> {
            if (message == null) {
                channel.sendMessage(nick + ": Incomplete command. Usage: !delay <job ID> [new delay in seconds]");
                return;
            }

            String[] split = message.split(" ", 2);
            String jobId = split[0];

            String dataDirectoryId = null;

            Job job = JobManager.get(jobId);
            if (job != null) {
                if (job.getType() != JobType.WIKITEAM3) {
                    channel.sendMessage(nick + ": !delay can only be used on wikiteam3 jobs.");
                    return;
                }

                if (job instanceof WikiTeam3Job wt3Job) {
                    // This is necessary because LoadedJob jobs will present themselves as JobType.WIKITEAM3
                    String resumeId = wt3Job.getArgs().getResume();
                    if (resumeId != null) {
                        channel.sendMessage(nick + ": Using job in data directory " + resumeId + " (of which " + jobId + " is a child.)");
                    }
                    dataDirectoryId = resumeId;
                }
            }

            if (dataDirectoryId == null) dataDirectoryId = jobId;

            File dumpDir = CommonTasks.findDumpDir(dataDirectoryId);
            if (dumpDir == null || !dumpDir.isDirectory()) {
                channel.sendMessage(nick + ": Job " + dataDirectoryId + " could not be found on disk.");
                return;
            }

            File configFile = new File(dumpDir, "config.json");
            if (!configFile.exists()) {
                channel.sendMessage(nick + ": Config file for job " + dataDirectoryId + " could not be found on disk.");
                return;
            }
            String config;
            try {
                config = new String(Files.readAllBytes(configFile.toPath()));
            } catch (IOException e) {
                SentryId eventId = Sentry.captureException(e);
                channel.sendMessage(nick + ": Disk I/O error while reading config file for job " + dataDirectoryId + " (" + eventId + ")");
                return;
            }

            JsonElement je = WikiBot.getGson().fromJson(config, JsonElement.class);
            JsonObject jo = je.getAsJsonObject();
            String delay = jo.get("delay").getAsString();

            if (split.length < 2) {
                channel.sendMessage(nick + ": Delay for job " + dataDirectoryId + " is " + delay + ".");
                return;
            }

            try {
                checkUserPermissions(channel, user, false);
            } catch (UserErrorException e) {
                channel.sendMessage(user.getNick() + ": " + e.getMessage());
                return;
            }

            double newDelay;

            try {
                newDelay = Double.parseDouble(split[1]);
            } catch (NumberFormatException e) {
                channel.sendMessage(nick + ": Invalid number \"" + split[1] + "\"");
                return;
            }

            jo.addProperty("delay", newDelay);

            String newConfig = new GsonBuilder().setPrettyPrinting().create().toJson(jo);

            try {
                Files.writeString(configFile.toPath(), newConfig);
            } catch (IOException e) {
                SentryId eventId = Sentry.captureException(e);
                channel.sendMessage(nick + ": Disk I/O error while writing config file for job " + dataDirectoryId + " (" + eventId + ")");
                return;
            }

            channel.sendMessage(String.format("%s: Set delay for job %s to %.1f (was %s)", nick, dataDirectoryId, newDelay, delay));
        });
        aliases.put("d", "delay");


        if (aliases.containsKey(command)) {
            commands.get(aliases.get(command)).run();
        }

        if (commands.get(command) != null) {
            commands.get(command).run();
        }
    }

    private void checkUserPermissions(Channel channel, User user, boolean shouldPause) throws UserErrorException {
        if (!isVoiced(channel, user)/* && !Boolean.parseBoolean(EnvConfig.getConfigs().get("is_test"))*/) {
            throw new UserErrorException("You don't have permission to do that! Please ask someone else to run this wiki for you.");
        }

        if (!submissionsEnabled && shouldPause) {
            if (isOped(channel, user)) {
                channel.sendMessage(user.getNick() + ": WARN - submissions are paused for a pending update. Please abort this job and try again later if it is non-urgent.");
            } else {
                throw new UserErrorException("Submissions are paused for a pending update. Please try again later.");
            }
        }
    }

    public static boolean isVoiced(Channel channel, User user) {
        Optional<SortedSet<ChannelUserMode>> modes = channel.getUserModes(user);
        if (modes.isPresent()) {
            for (ChannelUserMode mode : modes.get()) {
                return mode.getNickPrefix() == '@' || mode.getNickPrefix() == '+';
            }
        }
        return false;
    }

    public static boolean isOped(Channel channel, User user) {
        Optional<SortedSet<ChannelUserMode>> modes = channel.getUserModes(user);
        if (modes.isPresent()) {
            for (ChannelUserMode mode : modes.get()) {
                return mode.getNickPrefix() == '@';
            }
        }
        return false;
    }
}
