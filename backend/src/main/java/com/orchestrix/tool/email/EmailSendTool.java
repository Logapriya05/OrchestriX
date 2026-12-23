package com.orchestrix.tool.email;

import com.orchestrix.identity.domain.WorkspaceRole;
import com.orchestrix.tool.ParamRules;
import com.orchestrix.tool.ToolAudit;
import com.orchestrix.tool.ToolContext;
import com.orchestrix.tool.ToolDefinition;
import com.orchestrix.tool.ToolException;
import com.orchestrix.tool.ToolHandler;
import com.orchestrix.tool.ToolOutput;
import com.orchestrix.tool.ToolOutput.Type;
import java.time.Duration;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.stereotype.Component;

/**
 * Sends a real email through Resend. Always waits for a person's approval, and can only write to
 * addresses the server's owner listed.
 *
 * It is marked idempotent because running it again is safe: the ledger and the provider's
 * idempotency key together make a repeat of the same task return the first result.
 */
@Component
@EmailEnabled
public class EmailSendTool implements ToolHandler {

    static final String API_KEY = "api-key";
    static final int MAX_SUBJECT = 150;
    static final int MAX_MESSAGE = 5000;

    private final ToolDefinition definition;
    private final EmailProperties settings;
    private final EmailDeliveryLedger ledger;
    private final ResendClient resend;

    public EmailSendTool(EmailProperties settings, EmailDeliveryLedger ledger, ResendClient resend) {
        this.settings = settings;
        this.ledger = ledger;
        this.resend = resend;
        Map<String, String> parameters = new LinkedHashMap<>();
        parameters.put("to", "Recipient address; must be on the server's list of allowed recipients");
        parameters.put("subject", "Subject line (max " + MAX_SUBJECT + " chars)");
        parameters.put("message", "Plain text (max " + MAX_MESSAGE + " chars); omit when using inputFrom");
        parameters.put("inputFrom", "Optional: id of a dependency whose 'result' is used as the message");
        this.definition = new ToolDefinition("email.send", 1,
                "Send a real email. Always requires human approval.", WorkspaceRole.MEMBER, true,
                // Longer than the HTTP timeout, far shorter than the worker's lease.
                ResendClient.REQUEST_TIMEOUT.plus(Duration.ofSeconds(4)), true, 20,
                Map.of("result", ToolOutput.required(Type.TEXT, "Who it was sent to"),
                        "alreadySent", ToolOutput.required(Type.BOOLEAN, "True if an earlier attempt sent it"),
                        "providerMessageId", ToolOutput.optional(Type.TEXT, "The provider's id for the email")),
                parameters, Map.of(API_KEY, "RESEND_API_KEY"),
                ToolAudit.ofParams("to").andOutputs("providerMessageId", "alreadySent"));
    }

    @Override
    public ToolDefinition definition() {
        return definition;
    }

    @Override
    public List<String> validateParams(Map<String, Object> params) {
        Map<String, Object> p = params == null ? Map.of() : params;
        return ParamRules.of(p)
                .onlyKeys(Set.of("to", "subject", "message", ToolContext.INPUT_FROM))
                .check(p.get("to") instanceof String to && settings.allowedRecipients().contains(to.toLowerCase()),
                        "'to' must be one of the server's allowed recipients")
                .check(p.get("subject") instanceof String s && !s.isBlank() && s.length() <= MAX_SUBJECT
                                && s.chars().noneMatch(Character::isISOControl),
                        "'subject' must be one line of text, at most " + MAX_SUBJECT + " characters")
                .optionalString("message", MAX_MESSAGE)
                .requiredUnlessInputFrom("message")
                .errors();
    }

    @Override
    public Map<String, Object> execute(ToolContext context) throws ToolException {
        Object upstream = context.upstreamResult();
        String message = upstream != null ? upstream.toString() : (String) context.params().get("message");
        if (message == null || message.isBlank() || message.length() > MAX_MESSAGE) {
            throw ToolException.permanent("INVALID_INPUT", "Message is empty or longer than " + MAX_MESSAGE + " characters");
        }
        String to = (String) context.params().get("to");
        long task = context.taskExecutionId();

        return switch (ledger.reserve(task)) {
            case EmailDeliveryLedger.Reservation.AlreadySent sent -> output(to, sent.providerMessageId(), true);
            case EmailDeliveryLedger.Reservation.Unknown unknown -> throw deliveryUnknown();
            case EmailDeliveryLedger.Reservation.Send send ->
                    send(context.credentials().get(API_KEY), task, send, to, (String) context.params().get("subject"), message);
        };
    }

    private Map<String, Object> send(String apiKey, long task, EmailDeliveryLedger.Reservation.Send reservation, String to,
                                     String subject, String message) throws ToolException {
        ResendClient.Result result;
        try {
            result = resend.send(apiKey, reservation.providerKey(), to, subject, message);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw ToolException.retryable("INTERRUPTED", "Interrupted while sending");
        }
        switch (result) {
            case ResendClient.Result.Sent sent -> {
                ledger.markSent(task, sent.messageId());
                return output(to, sent.messageId(), false);
            }
            case ResendClient.Result.Refused refused -> {
                ledger.markRefused(task, reservation);
                String text = "Email provider refused the request: HTTP " + refused.httpStatus() + " " + refused.errorName();
                throw refused.retryable() ? ToolException.retryable("RATE_LIMITED", text)
                        : ToolException.permanent("PROVIDER_REJECTED", text);
            }
            case ResendClient.Result.Unclear unclear -> throw ToolException.retryable("PROVIDER_UNAVAILABLE",
                    "Email provider: " + unclear.reason() + ". Trying again cannot send it twice");
            case ResendClient.Result.KeyConflict conflict -> throw deliveryUnknown();
        }
    }

    private static ToolException deliveryUnknown() {
        return ToolException.permanent("DELIVERY_UNKNOWN", "An earlier attempt may have sent this email, so it was not "
                + "sent again. Check the provider's log; start a new run if it never arrived");
    }

    /** @param alreadySent an earlier attempt sent it and this one only found the record */
    private static Map<String, Object> output(String to, String messageId, boolean alreadySent) {
        Map<String, Object> output = new HashMap<>();
        output.put("result", "email sent to " + to);
        output.put("alreadySent", alreadySent);
        if (messageId != null) {
            output.put("providerMessageId", messageId);
        }
        return output;
    }
}
