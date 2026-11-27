package com.jb.business.bots.engine;

import com.ccp.business.CcpBusiness;
import com.ccp.constants.CcpOtherConstants;
import com.ccp.decorators.CcpJsonFieldName;
import com.ccp.decorators.CcpJsonRepresentation;
import com.ccp.especifications.db.utils.entity.decorators.engine.CcpEntityMetaData;
import com.ccp.json.fields.validation.CcpJsonCommonsFields;
import com.jb.entities.JbEntityBotUpdateId;
import com.jn.entities.JnEntityBotGroupMessageHandler;
import com.jn.json.fields.validation.JnJsonCommonsFields;
import com.jn.json.fields.validation.JnJsonInstantMessengerFields;
import com.jn.mensageria.JnFunctionMensageriaSender;

/**
 * Handles an update pushed by the instant messenger, which reaches the bot through the webhook (the reading by polling,
 * {@code jb_instant-messenger-listener_jobsnow_dependency-chooser}, was removed on 2026-11-15): it leaves the update in a
 * simplified form and hands it to the bot. The offset of the bot is kept in {@link JbEntityBotUpdateId}.
 * <p>
 * Since 2026-11-04 this business runs in the consumer of its own topic and only dispatches: it finds the command that
 * handles the message ({@code Bot.getCommandNameOf}) and publishes the message to the queue of that command of that bot
 * ({@link JbBusinessRunBotCommand}{@code ~<bot>~<command>}), where the bot runs. Only the consumers of the
 * dispatcher name the Pub/Sub sender in the column {@code senderClass} of {@code topicos.tsv} (since 2026-11-05):
 * without it the consumer uses the synchronous sender of the registry, and the publication would run the command right
 * here. The consumers of the commands keep the synchronous one. Threads: 1 in the queue of each bot ({@code JnBusinessHandleBotUpdate~<bot>}, since
 * 2026-11-05), 1 in each command of the support bot, 4 in each command of the user bot. Every command needs its line in {@code topicos.tsv}: a message to a topic that does not exist fails here.
 * </p><p>
 * Since 2026-11-27 the bots run commands only in the private chat ({@code chat.type} {@code private}): a message of a
 * group or a supergroup never reaches the bot engine (which would answer it with the list of commands); when it has a
 * text and the bot has a business for its groups ({@code jn_bot_group_message_handler}), it goes to the queue
 * {@link JbBusinessHandleGroupMessage}{@code ~<bot>}, otherwise it only moves the offset, as an update without message
 * does (the posts of a channel come as {@code channel_post}, not as {@code message}).
 * </p><p>
 * The offset is saved <b>before</b> the bot runs: an update may be delivered again (by Telegram, when the webhook answers
 * late or not 2xx; by the messaging, which since 2026-11-04 carries the update from the webhook to this business and
 * delivers again a message whose processing failed), and an update must not run twice (it may approve a ticket) nor, by
 * failing, hold the updates behind it. A delivery repeated is almost always that of the last update received, and it is
 * recognized by equality: the queue of each bot has a single thread, and the offset is kept by bot. A comparison of order would not do: after a week
 * without updates Telegram picks the next id at random, and a lower one would be ignored forever.
 */
public class JbBusinessReceiveBotUpdate implements CcpBusiness {

	/** Fields of the Telegram update and of the simplified message. */
	public static enum Fields implements CcpJsonFieldName{
		/** The id of the update. */
		update_id,
		/** The chat of the message. */
		chat,
		/** The sender of the message. */
		from,
		/** The user name of the sender. */
		username,
		/** The id of the update, in the simplified message. */
		updateId,
		/** The user name, in the simplified message. */
		userName,
		/** When the message was sent, in the simplified message. */
		sentAt,
		/** Whether the sender of the message is a bot, in the sender of the Telegram update. */
		is_bot,
		/** The text of a photo, a video or a document, in place of the text of the message. */
		caption,
		/** The type of the chat of a private conversation with the bot, the only one where the bots run commands. */
		PRIVATE_CHAT { public String getValue() { return "private"; } },
	}

	/** The single instance. */
	public static final JbBusinessReceiveBotUpdate INSTANCE = new JbBusinessReceiveBotUpdate();

	/** The offset before any update was received. */
	private static final Long FIRST_OFFSET = 0L;

	private JbBusinessReceiveBotUpdate() {}

	/**
	 * Saves the offset and publishes the message of the update, when it has one, to the queue of its command. A repeated
	 * delivery does nothing.
	 * @param json the update, with {@code botName}
	 * @return the same JSON
	 */
	public CcpJsonRepresentation apply(CcpJsonRepresentation json) {
		String botName = json.getAsString(JnJsonInstantMessengerFields.botName);
		Long updateId = json.getAsLongNumber(Fields.update_id);
		long nextOffset = updateId + 1;
		CcpJsonRepresentation offsetKey = CcpOtherConstants.EMPTY_JSON.put(JnJsonInstantMessengerFields.botName, botName);
		CcpEntityMetaData entityMetaData = JbEntityBotUpdateId.ENTITY.getEntityMetaData();
		CcpJsonRepresentation savedOffset = entityMetaData.getOneByIdOrHandleItIfThisIdWasNotFound(offsetKey, notFound -> notFound.put(JbEntityBotUpdateId.Fields.updateId, FIRST_OFFSET));
		Long lastOffset = savedOffset.getAsLongNumber(JbEntityBotUpdateId.Fields.updateId);
		boolean repeatedDelivery = lastOffset == nextOffset;

		if(repeatedDelivery) {
			return json;
		}

		CcpJsonRepresentation offsetToSave = offsetKey.put(JbEntityBotUpdateId.Fields.updateId, nextOffset);
		JbEntityBotUpdateId.ENTITY.save(offsetToSave);

		boolean thereIsNoMessage = false == json.containsAllFields(JnJsonInstantMessengerFields.message);

		if(thereIsNoMessage) {
			return json;
		}

		// since 2026-11-27 the bots run no command in groups, supergroups or channels: only in the private chat
		boolean notAPrivateChat = this.isNotAPrivateChat(json);

		if(notAPrivateChat) {
			this.handOverTheMessageOfTheGroup(json, botName, updateId);
			return json;
		}

		CcpJsonRepresentation message = this.getSimplifiedMessage(json, botName, updateId);
		JbBotType botType = JbBotType.valueOf(botName);
		Bot bot = botType.getBot();
		String commandName = bot.getCommandNameOf(message);
		JnFunctionMensageriaSender queueOfTheCommand = new JnFunctionMensageriaSender(JbBusinessRunBotCommand.INSTANCE, botName, commandName);
		queueOfTheCommand.execute(message);
		return json;
	}

	/**
	 * Hands the message of a group, when it has a text (or, since 2026-11-27, the caption of a photo) and was not sent by
	 * a bot, to the business seeded for the groups
	 * of the bot ({@link JnEntityBotGroupMessageHandler}), in the queue {@link JbBusinessHandleGroupMessage}{@code ~<bot>};
	 * a bot without that business ignores the messages of its groups. A message of a bot (since 2026-11-27: the user bot
	 * publishes and forwards job postings in the groups where the support bot is) is ignored, so that no bot answers
	 * another one.
	 * @param json the update
	 * @param botName the bot
	 * @param updateId the id of the update
	 */
	private void handOverTheMessageOfTheGroup(CcpJsonRepresentation json, String botName, Long updateId) {
		CcpJsonRepresentation telegramMessage = json.getInnerJson(JnJsonInstantMessengerFields.message);
		// since 2026-11-27 a photo with a caption is read by its caption (only the caption, not the image)
		boolean withText = telegramMessage.containsAllFields(CcpJsonCommonsFields.text);
		boolean withCaption = telegramMessage.containsAllFields(Fields.caption);

		// a member who joins or leaves, a photo without caption, a sticker: no text, nothing to hand over
		boolean nothingToRead = false == withText && false == withCaption;

		if(nothingToRead) {
			return;
		}

		// since 2026-11-27 no bot answers another one: the user bot publishes and forwards the job postings in the groups
		CcpJsonRepresentation sender = telegramMessage.getInnerJson(Fields.from);
		boolean sentByABot = sender.getAsBoolean(Fields.is_bot);

		if(sentByABot) {
			return;
		}

		CcpJsonRepresentation handlerKey = JnEntityBotGroupMessageHandler.getKey(botName);
		CcpEntityMetaData handlerMetaData = JnEntityBotGroupMessageHandler.ENTITY.getEntityMetaData();
		CcpJsonRepresentation handler = handlerMetaData.getOneByIdOrHandleItIfThisIdWasNotFound(handlerKey, notFound -> CcpOtherConstants.EMPTY_JSON);
		boolean withoutHandler = false == handler.containsAllFields(JnEntityBotGroupMessageHandler.Fields.business);

		if(withoutHandler) {
			return;
		}

		String business = handler.getAsString(JnEntityBotGroupMessageHandler.Fields.business);
		CcpJsonRepresentation message = this.getSimplifiedMessage(json, botName, updateId);
		CcpJsonFieldName fieldOfTheText = withText ? CcpJsonCommonsFields.text : Fields.caption;
		String text = telegramMessage.getAsString(fieldOfTheText);
		CcpJsonRepresentation messageWithItsText = message.put(JnJsonInstantMessengerFields.message, text);
		CcpJsonRepresentation messageWithItsBusiness = messageWithItsText.put(JnEntityBotGroupMessageHandler.Fields.business, business);
		JnFunctionMensageriaSender queueOfTheGroups = new JnFunctionMensageriaSender(JbBusinessHandleGroupMessage.INSTANCE, botName);
		queueOfTheGroups.execute(messageWithItsBusiness);
	}

	/**
	 * Whether the message of the update was written out of a private chat with the bot (a group, a supergroup or a
	 * channel), where the bots run no command since 2026-11-27.
	 * @param json the update
	 * @return {@code true} when the chat is not private
	 */
	private boolean isNotAPrivateChat(CcpJsonRepresentation json) {
		CcpJsonRepresentation telegramMessage = json.getInnerJson(JnJsonInstantMessengerFields.message);
		CcpJsonRepresentation chat = telegramMessage.getInnerJson(Fields.chat);
		String chatType = chat.getAsString(CcpJsonCommonsFields.type);
		String privateChat = Fields.PRIVATE_CHAT.getValue();
		boolean notAPrivateChat = false == privateChat.equals(chatType);
		return notAPrivateChat;
	}

	/**
	 * Simplifies an update: bot, chat id, message id, send time, update id, user name and text.
	 * @param json the update
	 * @param botName the bot
	 * @param updateId the id of the update
	 * @return the simplified message
	 */
	private CcpJsonRepresentation getSimplifiedMessage(CcpJsonRepresentation json, String botName, Long updateId) {
		CcpJsonRepresentation telegramMessage = json.getInnerJson(JnJsonInstantMessengerFields.message);
		CcpJsonRepresentation chat = telegramMessage.getInnerJson(Fields.chat);
		CcpJsonRepresentation sender = telegramMessage.getInnerJson(Fields.from);
		Long chatId = chat.getAsLongNumber(JnJsonCommonsFields.id);
		Long messageId = telegramMessage.getAsLongNumber(CcpJsonCommonsFields.message_id);
		Long sentAt = telegramMessage.getAsLongNumber(JnJsonCommonsFields.date);
		String userName = sender.getAsString(Fields.username);
		String typedValue = telegramMessage.getAsString(CcpJsonCommonsFields.text);

		CcpJsonRepresentation message = CcpOtherConstants.EMPTY_JSON
				.put(JnJsonInstantMessengerFields.botName, botName)
				.put(JnJsonInstantMessengerFields.chatId, chatId)
				.put(CcpJsonCommonsFields.message_id, messageId)
				.put(Fields.sentAt, sentAt)
				.put(Fields.updateId, updateId)
				.put(Fields.userName, userName)
				.put(JnJsonInstantMessengerFields.message, typedValue)
				;
		return message;
	}
}
