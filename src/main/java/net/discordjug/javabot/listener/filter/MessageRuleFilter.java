package net.discordjug.javabot.listener.filter;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpResponse.BodyHandlers;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.Base64;
import java.util.List;
import java.util.stream.Collectors;

import lombok.RequiredArgsConstructor;
import net.discordjug.javabot.data.config.BotConfig;
import net.discordjug.javabot.data.config.guild.MessageRule;
import net.discordjug.javabot.data.config.guild.MessageRule.MessageAction;
import net.discordjug.javabot.data.config.guild.ModerationConfig;
import net.discordjug.javabot.data.h2db.message_cache.MessageCache;
import net.discordjug.javabot.data.h2db.message_cache.model.CachedMessage;
import net.discordjug.javabot.util.Checks;
import net.discordjug.javabot.util.ExceptionLogger;
import net.discordjug.javabot.util.GsonUtils;
import net.dv8tion.jda.api.EmbedBuilder;
import net.dv8tion.jda.api.entities.Message.Attachment;
import net.dv8tion.jda.api.entities.User;
import net.dv8tion.jda.api.events.message.MessageUpdateEvent;
import net.dv8tion.jda.api.hooks.ListenerAdapter;
import net.dv8tion.jda.api.utils.TimeUtil;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.entities.Message;
import org.springframework.stereotype.Component;

/**
 * This {@link MessageFilter} acts on messages according to {@link MessageRule}s.
 * If a message rule matches, the corresponding action is executed.
 */
@Component
@RequiredArgsConstructor
public class MessageRuleFilter extends ListenerAdapter implements MessageFilter {

	private final BotConfig botConfig;
	private final MessageCache messageCache;

	@Override
	public MessageModificationStatus processMessage(MessageContent content) {

		ModerationConfig moderationConfig = botConfig.get(content.event().getGuild()).getModerationConfig();
		List<MessageRule> messageRules = moderationConfig.getMessageRules();

		MessageRule ruleToExecute = null;
		for (MessageRule rule : messageRules) {
			if (matches(content, rule)) {
				if (ruleToExecute == null || rule.getAction() == MessageAction.BLOCK) {
					ruleToExecute = rule;
				}
			}
		}
		MessageModificationStatus status = MessageModificationStatus.NOT_MODIFIED;
		if (ruleToExecute != null) {
			if (ruleToExecute.getAction() == MessageAction.BLOCK && !Checks.hasStaffRole(botConfig, content.event().getMember())) {
				blockMessage(content.event().getMessage());
				status = MessageModificationStatus.STOP_PROCESSING;
			}
			log(content, ruleToExecute, moderationConfig);
		}

		return status;
	}

	@Override
	public void onMessageUpdate(MessageUpdateEvent event) {
		Guild guild = event.getGuild();
		if (guild == null) {
			return;
		}
		ModerationConfig moderationConfig = botConfig.get(guild).getModerationConfig();
		Message msg = event.getMessage();
		List<MessageRule> messageRules = moderationConfig.getMessageRules();

		MessageRule ruleToExecute = null;
		for (MessageRule rule : messageRules) {
			if (matches(rule, msg.getAttachments(), msg, msg.getAuthor(), new StringBuilder(msg.getContentRaw()))) {
				if (ruleToExecute == null || rule.getAction() == MessageAction.BLOCK) {
					ruleToExecute = rule;
				}
			}
		}
		if (ruleToExecute == null) {
			return;
		}
		if (ruleToExecute.getAction() == MessageAction.BLOCK && !Checks.hasStaffRole(botConfig, event.getMember())) {
			blockMessage(msg);
		}
		log(ruleToExecute, moderationConfig, msg, msg.getAttachments(), "Message rule triggered on edited message");
	}
	
	private void blockMessage(Message message) {
		message.delete()
			.flatMap(_ -> message.getChannel().sendMessage(message.getAuthor().getAsMention() + " Your message has been deleted for moderative reasons. If you believe this happened by mistake, please contact the server staff."))
			.delay(Duration.ofSeconds(60))
			.flatMap(Message::delete)
			.queue();
	}

	private void log(MessageContent content, MessageRule ruleToExecute, ModerationConfig moderationConfig) {
		log(ruleToExecute, moderationConfig, content.event().getMessage(), content.attachments(), "Message rule triggered");
	}

	private void log(MessageRule ruleToExecute, ModerationConfig moderationConfig, Message message, List<Attachment> attachments, String title) {
		EmbedBuilder embed = messageCache.buildMessageCacheEmbed(
				message.getChannel(),
				message.getAuthor(),
				CachedMessage.of(message), "Message content")
			.setTitle(title)
			.addField("Rule description", "```\n" + GsonUtils.toJson(ruleToExecute) + "\n```", false);
		if (!attachments.isEmpty()) {
			embed.addField("Attachment hashes", computeAttachmentDescription(attachments), false);
		}
		moderationConfig.getLogChannel().sendMessageEmbeds(embed.build()).queue();
	}

	private boolean matches(MessageContent content, MessageRule rule) {
		return matches(rule, content.attachments(), content.event().getMessage(), content.event().getAuthor(), content.messageText());
	}

	private boolean matches(MessageRule rule, List<Attachment> attachments, Message message, User author,
			StringBuilder messageText) {
		if (rule.getMessageRegex() != null && !rule.getMessageRegex().matcher(messageText).matches()) {
			return false;
		}
		if (attachments.size() > rule.getMaxAttachments()) {
			return false;
		}
		if (attachments.size() < rule.getMinAttachments()) {
			return false;
		}
		boolean matchesSHA = rule.getAttachmentSHAs().isEmpty();
		for (Attachment attachment : attachments) {
			if (rule.getAttachmentNameRegex() != null && !rule.getAttachmentNameRegex().matcher(attachment.getFileName()).matches()) {
				return false;
			}
			if (!matchesSHA) {
				if (rule.getAttachmentSHAs().contains(computeSHA(attachment))) {
					matchesSHA = true;
				}
			}
		}
		if (!matchesSHA) {
			return false;
		}
		if (rule.getNoMessagesFromAuthorBeforeSeconds() > 0) {
			OffsetDateTime maxTime = message.getTimeCreated()
					.minusSeconds(rule.getNoMessagesFromAuthorBeforeSeconds());
			long authorId = author.getIdLong();
			return !hasMessagesOlderThan(maxTime, message.getGuild(), authorId);
		}
		return true;
	}
	
	private boolean hasMessagesOlderThan(OffsetDateTime maxTime, Guild guild, long authorId) {
		if (messageCache.cache.stream()
				.filter(msg -> TimeUtil.getTimeCreated(msg.getMessageId()).isBefore(maxTime))
				.anyMatch(msg -> msg.getAuthorId() == authorId)) {
			return true;
		}
		return guild.searchMessages()
			.authors(authorId)
			.maxId(TimeUtil.getDiscordTimestamp(maxTime.toInstant().toEpochMilli()))
			.complete().asResults().getTotalResults() > 0;
	}

	private String computeAttachmentDescription(List<Message.Attachment> attachments) {
		return attachments.stream()
				.map(attachment -> "- " + attachment.getUrl() + ": `" + computeSHA(attachment) + "`")
				.collect(Collectors.joining("\n"));
	}
	
	private String computeSHA(Attachment attachment) {
		try {
			HttpResponse<byte[]> res = HttpClient.newHttpClient().send(HttpRequest.newBuilder(URI.create(attachment.getProxyUrl())).build(), BodyHandlers.ofByteArray());
			MessageDigest digest = MessageDigest.getInstance("SHA-256");
			byte[] hash = digest.digest(res.body());
			return Base64.getEncoder().encodeToString(hash);
		} catch (IOException | InterruptedException | NoSuchAlgorithmException e) {
			ExceptionLogger.capture(e);
			return "";
		}
	}
	
	@Override
	public int getOrder() {
		return -100;//automod should run early
	}
}
