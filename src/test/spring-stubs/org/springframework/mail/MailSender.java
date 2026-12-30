package org.springframework.mail;

public interface MailSender {
    void send(String... messages);
}
