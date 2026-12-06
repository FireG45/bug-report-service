package ru.bre.storage.service;

import jakarta.mail.MessagingException;
import jakarta.mail.internet.MimeMessage;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.mail.MailException;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.mail.javamail.MimeMessageHelper;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;
import ru.bre.storage.dto.ReportEntity;
import ru.bre.storage.exception.ReportException;
import ru.bre.storage.util.ReportFileUtil;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.UUID;

@Service
public class ReportService {

    public record EmailAttachment(String name, File file) {
    }

    private final String from;
    private final JavaMailSender mailSender;

    public ReportService(@Value("${mail.from}") String from, JavaMailSender mailSender) {
        this.from = from;
        this.mailSender = mailSender;
    }

    public void report(ReportEntity reportEntity, UUID playerId) {
        List<File> tempFiles = new ArrayList<>();
        try {
            List<EmailAttachment> attachments = new ArrayList<>();
            attachments.addAll(copyAttachment(reportEntity.getImageFile(), "screenshot.png", tempFiles));
            attachments.addAll(copyAttachment(reportEntity.getLogFile(), "logs.log", tempFiles));
            sendEmail(buildSubject(reportEntity, playerId), reportEntity.getText(), attachments);
        } catch (IOException e) {
            throw new ReportException(e);
        } finally {
            tempFiles.forEach(File::delete);
        }
    }

    public void sendEmail(String subject, String text, List<EmailAttachment> attachments) {
        try {
            MimeMessage mimeMessage = mailSender.createMimeMessage();
            MimeMessageHelper messageHelper = new MimeMessageHelper(mimeMessage, true);

            messageHelper.setFrom(from);
            messageHelper.setTo(from);
            messageHelper.setSubject(sanitizeHeader(subject));
            messageHelper.setText(text);
            for (EmailAttachment attachment : attachments) {
                messageHelper.addAttachment(attachment.name(), attachment.file());
            }

            mailSender.send(mimeMessage);
        } catch (MessagingException | MailException e) {
            throw new ReportException(e);
        }
    }

    private List<EmailAttachment> copyAttachment(MultipartFile file,
                                                 String attachmentName,
                                                 List<File> tempFiles) throws IOException {
        if (file == null || file.isEmpty()) {
            return List.of();
        }
        File tempFile = ReportFileUtil.copyToTempFile(file);
        tempFiles.add(tempFile);
        return List.of(new EmailAttachment(attachmentName, tempFile));
    }

    private String buildSubject(ReportEntity reportEntity, UUID playerId) {
        String subject = reportEntity.getTitle() + " BUG REPORT " + new Date();
        if (playerId != null) {
            subject = "[player:" + playerId + "] " + subject;
        }
        return subject;
    }

    private String sanitizeHeader(String value) {
        return value.replaceAll("\\R", " ");
    }
}
