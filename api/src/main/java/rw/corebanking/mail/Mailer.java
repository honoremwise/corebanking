package rw.corebanking.mail;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.mail.SimpleMailMessage;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import rw.corebanking.config.CoreProperties;

/**
 * Sends plain-text email, after the current transaction commits and in the background: a request takes as long
 * whether or not a message goes out, and a slow or failing mail server never holds up or undoes a change.
 */
@Component
public class Mailer {

    private static final Logger log = LoggerFactory.getLogger(Mailer.class);

    private final ObjectProvider<JavaMailSender> sender;
    private final CoreProperties props;

    public Mailer(ObjectProvider<JavaMailSender> sender, CoreProperties props) {
        this.sender = sender;
        this.props = props;
    }

    public void send(String to, String subject, String text) {
        Runnable job = () -> Thread.ofVirtual().name("mail").start(() -> deliver(to, subject, text));
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    job.run();
                }
            });
        } else {
            job.run();
        }
    }

    private void deliver(String to, String subject, String text) {
        JavaMailSender mail = sender.getIfAvailable();
        if (mail == null) {
            log.warn("Email is not set up (SPRING_MAIL_HOST): a message \"{}\" was not sent.", subject);
            return;
        }
        try {
            SimpleMailMessage message = new SimpleMailMessage();
            message.setFrom(props.mailFrom());
            message.setTo(to);
            message.setSubject(subject);
            message.setText(text);
            mail.send(message);
        } catch (RuntimeException e) {
            log.error("Could not send the message \"{}\": {}", subject, e.getMessage());
        }
    }
}
