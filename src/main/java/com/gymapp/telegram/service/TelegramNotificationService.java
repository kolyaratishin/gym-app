package com.gymapp.telegram.service;

import com.gymapp.audit.ActivityLogger;
import com.gymapp.audit.AuditEventType;
import com.gymapp.audit.ErrorLogger;
import com.gymapp.membership.db.domain.Membership;
import com.gymapp.membership.db.domain.MembershipType;
import com.gymapp.membership.service.MembershipService;
import com.gymapp.telegram.bot.GymTelegramBot;
import com.gymapp.telegram.db.*;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class TelegramNotificationService {

    private static final int EXPIRING_DAYS_BEFORE = 3;
    private static final int LOW_VISITS_THRESHOLD = 2;

    private static final String MEMBERSHIP_CREATED_REFERENCE = "CREATED";
    private static final String MEMBERSHIP_CREATED_SOURCE =
            "TelegramNotificationService.sendMembershipCreatedNotification";
    private static final String MEMBERSHIP_CREATED_SENT =
            "Надіслано повідомлення про оформлення абонемента";
    private static final String MEMBERSHIP_CREATED_FAILED =
            "Не вдалося надіслати повідомлення про оформлення абонемента";

    private static final String LOW_VISITS_REFERENCE = "LOW";
    private static final String VISITS_EXHAUSTED_REFERENCE = "ZERO";

    private static final DateTimeFormatter DATE_FORMATTER =
            DateTimeFormatter.ofPattern("dd.MM.yyyy");

    private final MembershipService membershipService;
    private final TelegramAccountRepository telegramAccountRepository;
    private final TelegramNotificationRepository notificationRepository;
    private final GymTelegramBot telegramBot;

    private final ExecutorService membershipNotificationExecutor =
            Executors.newSingleThreadExecutor(task -> {
                Thread thread = new Thread(
                        task,
                        "telegram-membership-notifications"
                );
                thread.setDaemon(true);
                return thread;
            });

    public TelegramNotificationService(
            MembershipService membershipService,
            TelegramAccountRepository telegramAccountRepository,
            TelegramNotificationRepository notificationRepository,
            GymTelegramBot telegramBot
    ) {
        this.membershipService = membershipService;
        this.telegramAccountRepository = telegramAccountRepository;
        this.notificationRepository = notificationRepository;
        this.telegramBot = telegramBot;
    }

    public void sendMembershipCreatedNotificationAsync(
            Membership membership,
            MembershipType membershipType
    ) {
        Long membershipId = membership.getId();
        Long clientId = membership.getClientId();

        // Формуємо повідомлення до передачі у фоновий потік.
        String message = buildMembershipCreatedMessage(
                membership,
                membershipType
        );

        membershipNotificationExecutor.execute(() -> {
            String details = "membershipId=" + membershipId
                    + ", clientId=" + clientId;

            try {
                if (notificationRepository.exists(
                        membershipId,
                        TelegramNotificationType.MEMBERSHIP_CREATED,
                        MEMBERSHIP_CREATED_REFERENCE
                )) {
                    return;
                }

                Optional<TelegramAccount> account =
                        telegramAccountRepository.findByClientId(clientId);

                if (account.isEmpty()) {
                    return;
                }

                boolean success = telegramBot.sendMessage(
                        account.get().getTelegramChatId(),
                        message
                );

                if (!success) {
                    throw new IllegalStateException(
                            MEMBERSHIP_CREATED_FAILED
                    );
                }

                saveNotification(
                        clientId,
                        membershipId,
                        TelegramNotificationType.MEMBERSHIP_CREATED,
                        MEMBERSHIP_CREATED_REFERENCE
                );

                ActivityLogger.log(
                        AuditEventType.TELEGRAM_MESSAGE_SENT,
                        MEMBERSHIP_CREATED_SENT + " | " + details
                );
            } catch (Exception e) {
                ErrorLogger.log(
                        MEMBERSHIP_CREATED_SOURCE + " | " + details,
                        e
                );
            }
        });
    }

    private String buildMembershipCreatedMessage(
            Membership membership,
            MembershipType membershipType
    ) {
        StringBuilder message = new StringBuilder();

        message.append("✅ Ваш абонемент оформлено!\n\n")
                .append("🏋️ Абонемент: ")
                .append(membershipType.getName())
                .append("\n\n")
                .append("📅 Початок: ")
                .append(membership.getStartDate().format(DATE_FORMATTER));

        if (membership.getEndDate() != null) {
            message.append("\n📅 Діє до: ")
                    .append(membership.getEndDate().format(DATE_FORMATTER));
        }

        if (membershipType.isLimitedByVisits()
                && membership.getRemainingVisits() != null) {
            message.append("\n🎟 Доступно відвідувань: ")
                    .append(membership.getRemainingVisits());
        }

        message.append("\n\n💪 Дякуємо, що тренуєтесь з Plus Fit!");

        return message.toString();
    }

    public NotificationResult sendExpiringMembershipNotifications() {
        LocalDate today = LocalDate.now();

        LocalDate maxEndDate =
                today.plusDays(EXPIRING_DAYS_BEFORE);

        List<Membership> memberships =
                membershipService.findExpiringBetween(
                        today,
                        maxEndDate
                );

        int sent = 0;
        int skipped = 0;
        int failed = 0;

        for (Membership membership : memberships) {
            LocalDate endDate = membership.getEndDate();

            String referenceValue =
                    endDate.toString();

            if (alreadySent(
                    membership,
                    TelegramNotificationType.MEMBERSHIP_EXPIRING,
                    referenceValue
            )) {
                skipped++;
                continue;
            }

            Optional<TelegramAccount> telegramAccount =
                    telegramAccountRepository.findByClientId(
                            membership.getClientId()
                    );

            if (telegramAccount.isEmpty()) {
                skipped++;
                continue;
            }

            boolean success =
                    telegramBot.sendMessage(
                            telegramAccount.get()
                                    .getTelegramChatId(),
                            buildExpiringMessage(
                                    today,
                                    endDate
                            )
                    );

            if (!success) {
                failed++;
                continue;
            }

            saveNotification(
                    membership,
                    TelegramNotificationType.MEMBERSHIP_EXPIRING,
                    referenceValue
            );

            sent++;
        }

        return new NotificationResult(
                memberships.size(),
                sent,
                skipped,
                failed
        );
    }

    public NotificationResult sendExpiredMembershipNotifications() {
        List<Membership> memberships =
                membershipService.findExpired();

        int sent = 0;
        int skipped = 0;
        int failed = 0;

        for (Membership membership : memberships) {
            LocalDate endDate =
                    membership.getEndDate();

            String referenceValue =
                    endDate.toString();

            if (alreadySent(
                    membership,
                    TelegramNotificationType.MEMBERSHIP_EXPIRED,
                    referenceValue
            )) {
                skipped++;
                continue;
            }

            boolean hasActiveMembership =
                    membershipService
                            .findActiveByClientId(
                                    membership.getClientId()
                            )
                            .isPresent();

            if (hasActiveMembership) {
                skipped++;
                continue;
            }

            Optional<TelegramAccount> telegramAccount =
                    telegramAccountRepository.findByClientId(
                            membership.getClientId()
                    );

            if (telegramAccount.isEmpty()) {
                skipped++;
                continue;
            }

            boolean success =
                    telegramBot.sendMessage(
                            telegramAccount.get()
                                    .getTelegramChatId(),
                            buildExpiredMessage()
                    );

            if (!success) {
                failed++;
                continue;
            }

            saveNotification(
                    membership,
                    TelegramNotificationType.MEMBERSHIP_EXPIRED,
                    referenceValue
            );

            sent++;
        }

        return new NotificationResult(
                memberships.size(),
                sent,
                skipped,
                failed
        );
    }

    public boolean sendLowVisitsNotification(
            Membership membership
    ) {
        Integer remainingVisits =
                membership.getRemainingVisits();

        if (remainingVisits == null
                || remainingVisits <= 0
                || remainingVisits > LOW_VISITS_THRESHOLD) {
            return false;
        }

        if (alreadySent(
                membership,
                TelegramNotificationType.LOW_VISITS,
                LOW_VISITS_REFERENCE
        )) {
            return false;
        }

        Optional<TelegramAccount> telegramAccount =
                telegramAccountRepository.findByClientId(
                        membership.getClientId()
                );

        if (telegramAccount.isEmpty()) {
            return false;
        }

        boolean success =
                telegramBot.sendMessage(
                        telegramAccount.get()
                                .getTelegramChatId(),
                        buildLowVisitsMessage(
                                remainingVisits
                        )
                );

        if (!success) {
            return false;
        }

        saveNotification(
                membership,
                TelegramNotificationType.LOW_VISITS,
                LOW_VISITS_REFERENCE
        );

        return true;
    }

    public boolean sendVisitsExhaustedNotification(
            Membership membership
    ) {
        Integer remainingVisits =
                membership.getRemainingVisits();

        if (remainingVisits == null
                || remainingVisits > 0) {
            return false;
        }

        if (alreadySent(
                membership,
                TelegramNotificationType.MEMBERSHIP_VISITS_EXHAUSTED,
                VISITS_EXHAUSTED_REFERENCE
        )) {
            return false;
        }

        Optional<TelegramAccount> telegramAccount =
                telegramAccountRepository.findByClientId(
                        membership.getClientId()
                );

        if (telegramAccount.isEmpty()) {
            return false;
        }

        boolean success =
                telegramBot.sendMessage(
                        telegramAccount.get()
                                .getTelegramChatId(),
                        buildVisitsExhaustedMessage()
                );

        if (!success) {
            return false;
        }

        saveNotification(
                membership,
                TelegramNotificationType.MEMBERSHIP_VISITS_EXHAUSTED,
                VISITS_EXHAUSTED_REFERENCE
        );

        return true;
    }

    private boolean alreadySent(
            Membership membership,
            TelegramNotificationType type,
            String referenceValue
    ) {
        return notificationRepository.exists(
                membership.getId(),
                type,
                referenceValue
        );
    }

    private void saveNotification(
            Membership membership,
            TelegramNotificationType type,
            String referenceValue
    ) {
        saveNotification(
                membership.getClientId(),
                membership.getId(),
                type,
                referenceValue
        );
    }

    private void saveNotification(
            Long clientId,
            Long membershipId,
            TelegramNotificationType type,
            String referenceValue
    ) {
        TelegramNotification notification =
                new TelegramNotification();

        notification.setClientId(clientId);
        notification.setMembershipId(membershipId);

        notification.setType(type);

        notification.setReferenceValue(
                referenceValue
        );

        notification.setSentAt(
                LocalDateTime.now()
        );

        notificationRepository.save(
                notification
        );
    }

    private String buildExpiringMessage(
            LocalDate today,
            LocalDate endDate
    ) {
        long daysLeft =
                ChronoUnit.DAYS.between(
                        today,
                        endDate
                );

        String expirationText =
                switch ((int) daysLeft) {
                    case 0 -> "сьогодні";
                    case 1 -> "завтра";
                    case 2 -> "через 2 дні";
                    case 3 -> "через 3 дні";
                    default ->
                            endDate.format(
                                    DATE_FORMATTER
                            );
                };

        return """
                Нагадування 🏋️

                Ваш абонемент закінчується %s — %s.

                Будемо раді бачити вас у залі!
                """.formatted(
                expirationText,
                endDate.format(
                        DATE_FORMATTER
                )
        );
    }

    private String buildExpiredMessage() {
        return """
                Ваш абонемент закінчився 🏋️

                Будемо раді бачити вас знову!

                Продовжіть абонемент, щоб повернутися до тренувань 💪
                """;
    }

    private String buildLowVisitsMessage(
            int remainingVisits
    ) {
        return """
                Нагадування 🏋️

                У вашому абонементі залишилося %d відвідування.

                Не забудьте завчасно продовжити абонемент 💪
                """.formatted(
                remainingVisits
        );
    }

    private String buildVisitsExhaustedMessage() {
        return """
                Ваш абонемент завершився 🏋️

                Ви використали всі доступні відвідування.

                Продовжіть абонемент, щоб повернутися до тренувань 💪
                """;
    }

    public record NotificationResult(
            int found,
            int sent,
            int skipped,
            int failed
    ) {
    }
}