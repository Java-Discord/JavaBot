package net.discordjug.javabot.systems.starboard;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import net.discordjug.javabot.data.config.BotConfig;
import net.discordjug.javabot.data.config.guild.StarboardConfig;
import net.discordjug.javabot.systems.starboard.dao.StarboardRepository;
import net.discordjug.javabot.systems.starboard.model.StarboardEntry;
import net.discordjug.javabot.util.ExceptionLogger;
import net.discordjug.javabot.util.Responses;
import net.discordjug.javabot.util.UserUtils;
import net.dv8tion.jda.api.EmbedBuilder;
import net.dv8tion.jda.api.components.actionrow.ActionRow;
import net.dv8tion.jda.api.components.buttons.Button;
import net.dv8tion.jda.api.entities.*;
import net.dv8tion.jda.api.entities.Message.Attachment;
import net.dv8tion.jda.api.entities.MessageEmbed.Field;
import net.dv8tion.jda.api.entities.MessageEmbed.ImageInfo;
import net.dv8tion.jda.api.entities.channel.ChannelType;
import net.dv8tion.jda.api.entities.channel.middleman.MessageChannel;
import net.dv8tion.jda.api.entities.emoji.Emoji;
import net.dv8tion.jda.api.entities.emoji.UnicodeEmoji;
import net.dv8tion.jda.api.events.message.MessageDeleteEvent;
import net.dv8tion.jda.api.events.message.react.GenericMessageReactionEvent;
import net.dv8tion.jda.api.events.message.react.MessageReactionAddEvent;
import net.dv8tion.jda.api.events.message.react.MessageReactionRemoveEvent;
import net.dv8tion.jda.api.hooks.ListenerAdapter;
import net.dv8tion.jda.api.requests.restaction.MessageCreateAction;
import net.dv8tion.jda.api.utils.FileUpload;

import org.jetbrains.annotations.NotNull;
import org.springframework.dao.DataAccessException;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;

/**
 * Handles & manages all starboard interactions.
 */
@Slf4j
@RequiredArgsConstructor
public class StarboardManager extends ListenerAdapter {
	private final BotConfig botConfig;
	private final ExecutorService asyncPool;
	private final StarboardRepository starboardRepository;

	@Override
	public void onMessageReactionAdd(@NotNull MessageReactionAddEvent event) {
		if (shouldSkip(event)) {
			return;
		}
		if (isInvalidUser(event.getUser())) {
			return;
		}
		if (event.getMessageAuthorIdLong() == event.getUserIdLong()) {
			return;
		}
		handleReactionEvent(event.getGuild(), event.getEmoji(), event.getChannel(), event.getMessageIdLong());
	}

	@Override
	public void onMessageReactionRemove(@NotNull MessageReactionRemoveEvent event) {
		if (shouldSkip(event)) {
			return;
		}
		handleReactionEvent(event.getGuild(), event.getEmoji(), event.getChannel(), event.getMessageIdLong());
	}
	
	private boolean shouldSkip(GenericMessageReactionEvent event) {
		if (isInvalidChannel(event.getChannel())) {
			return true;
		}
		StarboardConfig config = botConfig.get(event.getGuild()).getStarboardConfig();
		if (config.getDisallowedChannelIds().contains(event.getChannel().getIdLong())) {
			return true;
		}
		if (config.getStarboardChannelId() == event.getChannel().getIdLong()) {
			return true;
		}
		return false;
	}
	
	private void handleReactionEvent(Guild guild, Emoji emoji, MessageChannel channel, long messageId) {
		asyncPool.submit(() -> {
			StarboardConfig config = botConfig.get(guild).getStarboardConfig();
			Set<Emoji> starEmojis = new HashSet<>(config.getEmojis());
			if (!starEmojis.contains(emoji)) return;
			channel.retrieveMessageById(messageId).queue(
					message -> {
						asyncPool.execute(()->{
							long stars = getReactionCountForEmotes(starEmojis, message);
							try {
								starboardRepository
									.getEntryByMessageId(message.getIdLong())
									.ifPresentOrElse(_ -> 
										updateStarboardMessage(message, stars, config)
									, ()->{
										if (stars >= config.getReactionThreshold()) {
											addMessageToStarboard(message, stars, config);
										} else if (stars < 1 && !removeMessageFromStarboard(message.getIdLong(), channel, config)) {
											log.error("Could not remove Message from Starboard");
										}
									});
							} catch (DataAccessException e) {
								ExceptionLogger.capture(e, StarboardManager.class.getSimpleName());
							}
						});
					}, e -> log.error("Could not add Message to Starboard", e)
			);
		});
	}

	private boolean isInvalidChannel(@NotNull MessageChannel channel) {
		ChannelType type = channel.getType();
		return type != ChannelType.TEXT && type != ChannelType.GUILD_PUBLIC_THREAD;
	}

	@Override
	public void onMessageDelete(@NotNull MessageDeleteEvent event) {
		if (isInvalidChannel(event.getChannel())) return;
		try {
			StarboardConfig config = botConfig.get(event.getGuild()).getStarboardConfig();
			Optional<StarboardEntry> entry;
			if (event.getChannel().getIdLong() == config.getStarboardChannelId()) {
				entry = starboardRepository.getEntryByStarboardMessageId(event.getMessageIdLong());
			} else {
				entry = starboardRepository.getEntryByMessageId(event.getMessageIdLong());
			}
			entry.ifPresent(e->{
				if (!removeMessageFromStarboard(e.getOriginalMessageId(), event.getChannel(), config)) {
					log.error("Could not remove Message from Starboard");
				}
			});

		} catch (DataAccessException e) {
			ExceptionLogger.capture(e, getClass().getSimpleName());
		}
	}

	private boolean isInvalidUser(User user) {
		return user == null || user.isBot() || user.isSystem();
	}

	/**
	 * Attemps to get the amount of reactions for the given emotes.
	 *
	 * @param emojis  The emotes that included in the count.
	 * @param message The message.
	 * @return The amount of reactions.
	 */
	private long getReactionCountForEmotes(Set<Emoji> emojis, @NotNull Message message) {
		return message.getReactions().stream()
				.filter(r -> emojis.contains(r.getEmoji()))
				.flatMap(reaction -> reaction.retrieveUsers().complete().stream())
				.filter(user -> !isInvalidUser(user))
				.mapToLong(User::getIdLong)
				.filter(userId -> userId != message.getAuthor().getIdLong())
				.distinct()
				.count();
	}

	private void addMessageToStarboard(Message message, long stars, @NotNull StarboardConfig config) throws DataAccessException {
		if (stars < config.getReactionThreshold()) return;
		List<MessageEmbed> embeds = buildStarboardEmbeds(message);
		MessageCreateAction action = config.getStarboardChannel()
				.sendMessage(String.format("%s %s", config.getEmojis().get(0), stars))
				.addComponents(ActionRow.of(Button.link(message.getJumpUrl(), "Jump to Message")))
				.setEmbeds(embeds);
		List<Attachment> attachments = message.getAttachments();
		
		if(attachments.size() > 1) {
			for (Message.Attachment a : attachments) {
				try {
					action.addFiles(FileUpload.fromData(a.getProxy().download().get(), a.getFileName()));
				} catch (InterruptedException | ExecutionException e) {
					action.addContent("Could not add Attachment: " + a.getFileName());
					ExceptionLogger.capture(e);
					if(e instanceof InterruptedException) {
						Thread.currentThread().interrupt();
					}
				}
			}
		}
		
		action.queue(starboardMessage -> {
				StarboardEntry entry = new StarboardEntry();
				entry.setOriginalMessageId(message.getIdLong());
				entry.setGuildId(message.getGuild().getIdLong());
				entry.setChannelId(message.getChannel().getIdLong());
				entry.setAuthorId(message.getAuthor().getIdLong());
				entry.setStarboardMessageId(starboardMessage.getIdLong());
				asyncPool.execute(()->{
					try {
						starboardRepository.insert(entry);
					} catch (DataAccessException e) {
						ExceptionLogger.capture(e, StarboardManager.class.getSimpleName());
					}
				});
			}, e -> log.error("Could not send Message to Starboard", e)
		);
	}

	private void updateStarboardMessage(@NotNull Message message, long stars, @NotNull StarboardConfig config) throws DataAccessException {
		Optional<StarboardEntry> starboardEntry = starboardRepository.getEntryByMessageId(message.getIdLong());
		starboardEntry.ifPresentOrElse(entry->{
			long starboardId = entry.getStarboardMessageId();
			config.getStarboardChannel().retrieveMessageById(starboardId).queue(
					starboardMessage -> {
						if (starboardMessage.getAuthor().getIdLong() != message.getJDA().getSelfUser().getIdLong()) {
							log.error("Could not update/edit Starboard entry ({}), as it was created by another account.", starboardEntry);
							return;
						}
						if (stars < 1) {
							try {
								if (!removeMessageFromStarboard(message.getIdLong(), message.getChannel(), config)) {
									log.error("Could not remove Message from Starboard");
								}
							} catch (DataAccessException e) {
								ExceptionLogger.capture(e, getClass().getSimpleName());
							}
						} else {
							UnicodeEmoji starEmote = config.getEmojis().get(0);
							if (stars > 5 && config.getEmojis().size() > 1) {
								starEmote = config.getEmojis().get(1);
							}
							if (stars > 10 && config.getEmojis().size() > 2) {
								starEmote = config.getEmojis().get(2);
							}
							starboardMessage.editMessage(
											String.format("%s %s | %s", starEmote, stars, message.getChannel().getAsMention()))
									.queue();
						}
					}, e -> {
						log.error("Could not retrieve original Message. Deleting corresponding Starboard Entry...");
						try {
							removeMessageFromStarboard(message.getIdLong(), message.getChannel(), config);
						} catch (DataAccessException ex) {
							ex.printStackTrace();
						}
					}
			);
		}, ()->log.error("updateStarboardMessage called but StarboardEntry was not found"));

	}

	private boolean removeMessageFromStarboard(long messageId, MessageChannel channel, StarboardConfig config) throws DataAccessException {
		Optional<StarboardEntry> entry = starboardRepository.getEntryByMessageId(messageId);
		if (entry.isEmpty()) return false;
		if (!channel.equals(config.getStarboardChannel())) {
			config.getStarboardChannel().retrieveMessageById(entry.get().getStarboardMessageId()).queue(
					starboardMessage -> starboardMessage.delete().queue(), ExceptionLogger::capture
			);
		}
		starboardRepository.delete(messageId);
		log.info("Removed Starboard Entry with message Id {}", messageId);
		return true;
	}

	private @NotNull List<MessageEmbed> buildStarboardEmbeds(@NotNull Message message) {
		User author = message.getAuthor();
		EmbedBuilder builder = new EmbedBuilder()
				.setAuthor(UserUtils.getUserTag(author), message.getJumpUrl(), author.getEffectiveAvatarUrl())
				.setColor(Responses.Type.DEFAULT.getColor())
				.setDescription(message.getContentRaw())
				.setFooter("#" + message.getChannel().getName());
		
		List<MessageEmbed> originalEmbeds = message.getEmbeds();
		List<MessageEmbed> additionalEmbeds = new ArrayList<>();
		if(originalEmbeds.size() > 0) {
			MessageEmbed firstEmbed = originalEmbeds.get(0);
			for(Field field : firstEmbed.getFields()) {
				builder.addField(field);
			}
			ImageInfo image = firstEmbed.getImage();
			if(image != null && image.getUrl() != null) {
				builder.setImage(image.getUrl());
			} else if (isImageLikeEmbed(firstEmbed)) {
				addImage(builder, firstEmbed, firstEmbed);
				additionalEmbeds = getAdditionalEmbeds(originalEmbeds);
			}
			String desc = message.getContentRaw();
			if(desc == null || desc.isEmpty() && builder.getDescriptionBuilder().isEmpty()) {
				builder.setDescription(firstEmbed.getDescription());
			}
		}
		
		List<Attachment> attachments = message.getAttachments();
		if(attachments.size() == 1) {
			builder.setImage(attachments.get(0).getUrl());
		}
		
		List<MessageEmbed> finalEmbeds = new ArrayList<>();
		finalEmbeds.add(builder.build());
		finalEmbeds.addAll(additionalEmbeds);
		
		return finalEmbeds;
	}

	private List<MessageEmbed> getAdditionalEmbeds(List<MessageEmbed> originalEmbeds) {
		List<MessageEmbed> additionalEmbeds = new ArrayList<>();
		for(int i = 1; i < Math.min(originalEmbeds.size(), Message.MAX_EMBED_COUNT); i++) {
			MessageEmbed embed = originalEmbeds.get(i);
			if (isImageLikeEmbed(embed)) {
				EmbedBuilder eb = new EmbedBuilder();
				addImage(eb, originalEmbeds.get(0), embed);
				additionalEmbeds.add(eb.build());
			}
		}
		return additionalEmbeds;
	}

	private void addImage(EmbedBuilder eb, MessageEmbed firstEmbed, MessageEmbed embedToAddImage) {
		// according to https://www.reddit.com/r/discordapp/comments/raz4kl/finally_a_way_to_display_multiple_images_in_an/,
		// all embeds need to use the same URL to be combined into a single embed with multiple images
		eb
			.setImage(embedToAddImage.getUrl())
			.setUrl(firstEmbed.getUrl());
	}

	private boolean isImageLikeEmbed(MessageEmbed embed) {
		return embed.getType() == EmbedType.IMAGE || embed.getType() == EmbedType.VIDEO || embed.getType() == EmbedType.GIFV;
	}
}
