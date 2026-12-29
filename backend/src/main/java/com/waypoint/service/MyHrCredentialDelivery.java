package com.waypoint.service;

import com.waypoint.enums.LoginEmailResult;
import com.waypoint.enums.UserRole;
import com.waypoint.service.google.GmailApiEmailService;
import com.waypoint.service.google.GoogleOAuthClient;
import com.waypoint.service.google.PlatformGmailApiEmailService;
import jakarta.mail.SendFailedException;
import lombok.RequiredArgsConstructor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.mail.MailAuthenticationException;
import org.springframework.mail.MailSendException;
import org.springframework.stereotype.Component;

import java.io.IOException;

/**
 * Emails a new HR/Employee their Login ID and temporary password through the
 * existing {@link EmailService}. Returns whether the email was accepted for sending
 * and never throws, so a mail problem cannot undo an already-saved account.
 * The password is never logged.
 */
@Component
@RequiredArgsConstructor
public class MyHrCredentialDelivery {

    private static final Logger logger = LoggerFactory.getLogger(MyHrCredentialDelivery.class);

    private final EmailService emailService;
    private final MyHrCredentialEmailTemplateService templates;
    private final OrganizationEmailIdentityResolver identityResolver;

    @Value("${waypoint.mail.enabled:false}")
    private boolean mailEnabled;

    @Value("${waypoint.app.frontend-base-url:http://localhost:5173}")
    private String frontendBaseUrl;

    /** {@code failureReason} is shown to HR and Company Admins; it is set only for a FAILED result. */
    public record Outcome(LoginEmailResult result, String failureReason) {
        static final Outcome SENT = new Outcome(LoginEmailResult.SENT, null);
        static final Outcome UNCONFIRMED = new Outcome(LoginEmailResult.UNCONFIRMED, null);

        static Outcome failed(String reason) { return new Outcome(LoginEmailResult.FAILED, reason); }
    }

    /**
     * @param recipientEmail the validated email stored on the new account
     * @param organizationId a non-null id sends with that organization's From display name, Reply-To and authorized
     *                       From address; null sends with the global identity
     */
    public Outcome deliver(String recipientEmail, UserRole role, String organizationName,
                           String loginId, String temporaryPassword, String organizationId) {
        if (!mailEnabled) {
            // EmailService silently skips sends while mail is disabled; do not report that as delivered.
            logger.warn("Welcome email not sent [loginId={}, reason=MAIL_DISABLED]", loginId);
            return Outcome.failed("Email sending is turned off on this server.");
        }
        try {
            String signInUrl = frontendBaseUrl.replaceAll("/+$", "") + "/myhr/login";
            emailService.sendHtmlEmail(recipientEmail, MyHrCredentialEmailTemplateService.SUBJECT,
                    templates.html(role, organizationName, loginId, temporaryPassword, signInUrl),
                    templates.text(role, organizationName, loginId, temporaryPassword, signInUrl),
                    identityResolver.forOrganization(organizationId));
            return Outcome.SENT;
        } catch (RuntimeException exception) {
            Outcome outcome = classify(exception);
            logger.error("Failed to email welcome credentials [loginId={}, result={}, cause={}]",
                    loginId, outcome.result(), exception.getClass().getSimpleName());
            return outcome;
        }
    }

    /** Tells a message that was certainly not sent from one the mail server may already have accepted. */
    static Outcome classify(RuntimeException failure) {
        if (failure instanceof GmailApiEmailService.DeliveryUncertain) return Outcome.UNCONFIRMED;
        if (failure instanceof PlatformGmailApiEmailService.Unavailable unavailable) {
            return ("GMAIL_" + GoogleOAuthClient.NO_RESPONSE).equals(unavailable.code()) ? Outcome.UNCONFIRMED
                    : Outcome.failed("The email service did not accept the message.");
        }
        if (failure instanceof RoutingEmailService.OrganizationEmailAuthorizationRequired) {
            return Outcome.failed("The organization's Google email account needs to be connected.");
        }
        if (failure instanceof MailAuthenticationException) {
            return Outcome.failed("The mail server rejected Waypoint's sign-in. Contact support.");
        }
        if (failure instanceof MailSendException send) {
            // Spring sets a cause only when it could not connect; a failure while sending is in the message exceptions.
            if (send.getCause() != null) return Outcome.failed("The mail server could not be reached.");
            for (Exception message : send.getMessageExceptions()) {
                for (Throwable t = message; t != null; t = t.getCause() == t ? null : t.getCause()) {
                    if (t instanceof SendFailedException refused && refused.getInvalidAddresses() != null
                            && refused.getInvalidAddresses().length > 0) {
                        return Outcome.failed("The mail server refused this email address.");
                    }
                    // Connected, but the connection timed out or dropped before the server confirmed.
                    if (t instanceof IOException) return Outcome.UNCONFIRMED;
                }
            }
        }
        return Outcome.failed("The email could not be sent.");
    }
}
