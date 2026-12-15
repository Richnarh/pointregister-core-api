package com.pointregister.notification;

import com.pointregister.factory.EmailSendException;
import com.pointregister.factory.EmailService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.UUID;

/**
 * The application's emails (verification now; invitations and resets later), sent through {@link EmailService}
 * once the transaction that asked for them has committed, so a rolled-back sign-up sends nothing.
 * <p>
 * {@code notification.log-codes=true} (local profile only) also logs codes and links, for working without Mailpit.
 */
@Service
public class Mailer {
    private static final Logger log = LoggerFactory.getLogger(Mailer.class);

    private final EmailService emailService;
    private final String appUrl;
    private final boolean logCodes;

    public Mailer(EmailService emailService,
                  @Value("${app.web-url}") String appUrl,
                  @Value("${notification.log-codes:false}") boolean logCodes) {
        this.emailService = emailService;
        this.appUrl = appUrl;
        this.logCodes = logCodes;
    }

    public void sendEmailVerification(String to, String fullName, String code, String linkToken) {
        String link = appUrl + "/verify-email?token=" + linkToken;
        if (logCodes) log.info("[local] verification code for {}: {} ({})", to, code, link);
        String name = fullName == null || fullName.isBlank() ? "there" : fullName;
        afterCommit(() -> emailService.builder()
                .to(to)
                .subject("Verify your email address")
                .textContent("Hello " + name + ",\n\nYour verification code is " + code + ".\n\n"
                        + "Or open this link: " + link + "\n\nThe code and link are valid for 24 hours.")
                .send());
    }

    /** A plain-text email (an enquiry's receipt, the sales copy, a manual invoice), sent after the transaction commits. */
    public void sendPlain(String to, String subject, String text) {
        if (to == null || to.isBlank()) return;
        afterCommit(() -> emailService.builder().to(to).subject(subject).textContent(text).send());
    }

    /** A password reset code and link, valid 1 hour. */
    public void sendPasswordReset(String to, String fullName, String code, String linkToken) {
        String link = appUrl + "/reset?token=" + linkToken;
        if (logCodes) log.info("[local] reset code for {}: {} ({})", to, code, link);
        String name = fullName == null || fullName.isBlank() ? "there" : fullName;
        afterCommit(() -> emailService.builder()
                .to(to)
                .subject("Reset your password")
                .textContent("Hello " + name + ",\n\nYour password reset code is " + code + ".\n\nOr open this link: " + link
                        + "\n\nThe code and link are valid for 1 hour. If you didn't ask for this, ignore this email: "
                        + "your password stays the same.")
                .send());
    }

    /** The code that confirms linking a Google or Apple account to an existing account. */
    public void sendLinkCode(String to, String fullName, String providerName, String code) {
        if (logCodes) log.info("[local] link code for {}: {}", to, code);
        String name = fullName == null || fullName.isBlank() ? "there" : fullName;
        afterCommit(() -> emailService.builder()
                .to(to)
                .subject("Confirm signing in with " + providerName)
                .textContent("Hello " + name + ",\n\nSomeone asked to sign in to your account with " + providerName
                        + ". If it was you, enter this code: " + code + "\n\nThe code is valid for 10 minutes. "
                        + "If it wasn't you, ignore this email: nothing changes without the code.")
                .send());
    }

    /** Tells the person about a change to how they sign in (2FA on or off, new recovery codes). */
    public void sendSecurityNotice(String to, String fullName, String what) {
        String name = fullName == null || fullName.isBlank() ? "there" : fullName;
        afterCommit(() -> emailService.builder()
                .to(to)
                .subject("Security change on your account")
                .textContent("Hello " + name + ",\n\n" + what + "\n\nIf this wasn't you, sign in and check your "
                        + "security settings, or contact your organisation's administrator.")
                .send());
    }

    /** The code that confirms a work email address (Apple relay users). */
    public void sendWorkEmailCode(String to, String fullName, String code) {
        if (logCodes) log.info("[local] work email code for {}: {}", to, code);
        codeEmail(to, fullName, "Confirm your work email", "Your code to confirm this work email is " + code
                + ".\n\nThe code is valid for 15 minutes. If you didn't ask for this, ignore this email.");
    }

    /** A sign-in code of the email factor. */
    public void sendSignInCode(String to, String fullName, String code) {
        if (logCodes) log.info("[local] sign-in code for {}: {}", to, code);
        codeEmail(to, fullName, "Your sign-in code", "Your sign-in code is " + code + ".\n\nThe code is valid for 5 minutes. "
                + "If you aren't signing in, someone may know your password: change it now.");
    }

    /** The code that turns on email sign-in codes. */
    public void sendFactorCode(String to, String fullName, String code) {
        if (logCodes) log.info("[local] email factor code for {}: {}", to, code);
        codeEmail(to, fullName, "Turn on email sign-in codes", "Your code to turn on email sign-in codes is " + code
                + ".\n\nThe code is valid for 5 minutes.");
    }

    private void codeEmail(String to, String fullName, String subject, String body) {
        String name = fullName == null || fullName.isBlank() ? "there" : fullName;
        afterCommit(() -> emailService.builder()
                .to(to)
                .subject(subject)
                .textContent("Hello " + name + ",\n\n" + body)
                .send());
    }

    /** The invitation link; {@code token} is the raw token the accept page posts back. */
    public void sendInvitation(String to, String organisationName, String inviterName, String roleName, String token) {
        String link = appUrl + "/invite/" + token;
        if (logCodes) log.info("[local] invitation for {}: {}", to, link);
        String inviter = inviterName == null || inviterName.isBlank() ? "A colleague" : inviterName;
        afterCommit(() -> emailService.builder()
                .to(to)
                .subject("You're invited to " + organisationName)
                .textContent(inviter + " has invited you to join " + organisationName + " as " + roleName + ".\n\n"
                        + "Accept the invitation: " + link + "\n\nThe link is valid for 7 days.")
                .send());
    }

    /**
     * A movement past its expected date, to the requester and the branch managers. {@code what} says where the assets
     * are, e.g. "3 assets in transit from Accra Head Office to Tema Depot, expected on 2 Dec 2026".
     */
    public void sendMovementOverdue(String to, String fullName, String number, String what, UUID movementId) {
        String link = appUrl + "/movements/" + movementId;
        String name = fullName == null || fullName.isBlank() ? "there" : fullName;
        afterCommit(() -> emailService.builder()
                .to(to)
                .subject("Overdue: movement " + number)
                .textContent("Hello " + name + ",\n\nMovement " + number + " is overdue: " + what + ".\n\n"
                        + "Open it to receive the assets, report a difference or move the expected date: " + link)
                .send());
    }

    /**
     * A check-out past its due date, to the member holding the asset and those who manage custody at its branch.
     * {@code what} names the asset, e.g. "Laptop (ICT-0042), checked out to Ama Mensah, due on 2 Dec 2026".
     */
    public void sendCheckoutOverdue(String to, String fullName, String what, UUID assetId) {
        String link = appUrl + "/assets/" + assetId;
        String name = fullName == null || fullName.isBlank() ? "there" : fullName;
        afterCommit(() -> emailService.builder()
                .to(to)
                .subject("Overdue: " + what.split(",")[0])
                .textContent("Hello " + name + ",\n\nThis check-out is overdue: " + what + ".\n\n"
                        + "Check the asset in, or agree a new date and check it out again: " + link)
                .send());
    }

    /**
     * A step of a transfer between organisations, to the members concerned on one side: {@code text} says what happened
     * and what to do; the link opens the transfer.
     */
    public void sendTransferNotice(String to, String fullName, String subject, String text, UUID transferId) {
        String link = appUrl + "/transfers/" + transferId;
        String name = fullName == null || fullName.isBlank() ? "there" : fullName;
        afterCommit(() -> emailService.builder()
                .to(to)
                .subject(subject)
                .textContent("Hello " + name + ",\n\n" + text + "\n\nOpen the transfer: " + link)
                .send());
    }

    /**
     * A maintenance notice (a fault, a work order, a part, a contract) to one member: {@code text} says what happened and
     * what to do; {@code path} is the web page to open (e.g. "/work-orders/{id}").
     */
    public void sendMaintenanceNotice(String to, String fullName, String subject, String text, String path) {
        String link = appUrl + path;
        String name = fullName == null || fullName.isBlank() ? "there" : fullName;
        afterCommit(() -> emailService.builder()
                .to(to)
                .subject(subject)
                .textContent("Hello " + name + ",\n\n" + text + "\n\nOpen it: " + link)
                .send());
    }

    /**
     * A plain notice (a data export ready, a privacy request received, a security incident notice). {@code path}, when
     * set, is the web page to open; {@code fullName} may be null.
     */
    public void sendNotice(String to, String fullName, String subject, String text, String path) {
        String name = fullName == null || fullName.isBlank() ? "there" : fullName;
        String body = "Hello " + name + ",\n\n" + text + (path == null ? "" : "\n\nOpen it: " + appUrl + path);
        afterCommit(() -> emailService.builder()
                .to(to)
                .subject(subject)
                .textContent(body)
                .send());
    }

    /** Sends on a small background pool: no request waits for the mail server. */
    private static final java.util.concurrent.ExecutorService SENDER = java.util.concurrent.Executors.newFixedThreadPool(2, r -> {
        Thread t = new Thread(r, "mail-sender");
        t.setDaemon(true);
        return t;
    });

    private static void afterCommit(Runnable send) {
        Runnable guarded = () -> SENDER.execute(() -> {
            try {
                send.run();
            } catch (RuntimeException e) {
                // after commit: the change is saved, so a mail failure must not turn the response into an error
                log.warn("Email could not be sent ({}): {}", e instanceof EmailSendException ? "send" : e.getClass().getSimpleName(), com.pointregister.utils.LogMasks.safe(e.getMessage()));
            }
        });
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    guarded.run();
                }
            });
        } else {
            guarded.run();
        }
    }
}
