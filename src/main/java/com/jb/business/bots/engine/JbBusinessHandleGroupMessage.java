package com.jb.business.bots.engine;

import com.ccp.business.CcpBusiness;
import com.ccp.decorators.CcpJsonRepresentation;
import com.ccp.decorators.CcpReflectionConstructorDecorator;
import com.ccp.decorators.CcpStringDecorator;
import com.jn.entities.JnEntityBotGroupMessageHandler;

/**
 * Runs, by its class name, the business that handles the messages of the groups of a bot (since 2026-11-27): the one
 * seeded in {@link JnEntityBotGroupMessageHandler} by the cost center of the data it works on, which the bot engine does
 * not import. It runs in the queue {@code JbBusinessHandleGroupMessage~<bot>}, apart from the queue of the bot, so that
 * the work of a message of a group (a search of resumes, for a job posting) does not hold the commands of the private
 * chats. {@link JbBusinessReceiveBotUpdate} publishes there the simplified message with the name of that business.
 */
public class JbBusinessHandleGroupMessage implements CcpBusiness {

	/** The single instance. */
	public static final JbBusinessHandleGroupMessage INSTANCE = new JbBusinessHandleGroupMessage();

	private JbBusinessHandleGroupMessage() {}

	/**
	 * Runs the business named in the message over it.
	 * @param json the simplified message of the group, with {@code business}
	 * @return what the business answers
	 */
	public CcpJsonRepresentation apply(CcpJsonRepresentation json) {
		String businessName = json.getAsString(JnEntityBotGroupMessageHandler.Fields.business);
		CcpStringDecorator businessNameDecorator = new CcpStringDecorator(businessName);
		CcpReflectionConstructorDecorator reflection = businessNameDecorator.reflection();
		CcpBusiness business = reflection.newInstance();
		CcpJsonRepresentation handled = business.execute(json);
		return handled;
	}
}
