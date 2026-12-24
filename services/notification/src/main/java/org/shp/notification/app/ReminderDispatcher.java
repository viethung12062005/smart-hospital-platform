package org.shp.notification.app;

import jakarta.mail.internet.AddressException;
import jakarta.mail.internet.InternetAddress;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.Arrays;
import java.util.Date;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.bson.Document;
import org.shp.notification.config.NotificationChannelSettings;
import org.shp.notification.config.ReminderDispatchProperties;
import org.shp.notification.domain.NotificationPreferences;
import org.shp.notification.domain.QuietHoursPolicy;
import org.shp.notification.domain.ReminderKind;
import org.shp.notification.infra.MongoDeviceTokenStore;
import org.shp.notification.infra.MongoPreferenceStore;
import org.shp.notification.infra.MongoReminderWorkQueue;
import org.shp.notification.infra.ReminderSlaMetrics;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

/**
 * Prepares and dispatches one already-claimed reminder through {@link ReminderSender}.
 *
 * <p>Applies message-semantic expiry rules, appointment-state revalidation, shared enabled-channel
 * routing (without mutating stored preferences), quiet-hours deferral without resetting the SLA
 * baseline, distinct contact lookup outcomes, and single-line template rendering. Contact details
 * and rendered content stay in memory only and are never written to MongoDB or logs.
 */
@Service
public class ReminderDispatcher {

  private static final Logger LOG = LoggerFactory.getLogger(ReminderDispatcher.class);

  private static final String DEFAULT_LOCALE = "vi";
  private static final ZoneId BUSINESS_ZONE = ZoneId.of("Asia/Ho_Chi_Minh");
  private static final DateTimeFormatter DISPLAY_TIME =
      DateTimeFormatter.ofPattern("HH:mm dd/MM/yyyy").withZone(BUSINESS_ZONE);

  private final MongoReminderWorkQueue workQueue;
  private final ReminderSender sender;
  private final ContactClient contactClient;
  private final MongoPreferenceStore preferenceStore;
  private final MongoDeviceTokenStore deviceTokenStore;
  private final NotificationTemplateRenderer templateRenderer;
  private final QuietHoursPolicy quietHoursPolicy;
  private final Clock clock;
  private final ReminderDispatchProperties properties;
  private final NotificationChannelSettings channelSettings;
  private final ReminderSlaMetrics slaMetrics;
  private final AppointmentStatusClient appointmentStatusClient;

  private enum ContactStatus {
    FOUND,
    NOT_FOUND,
    UNAVAILABLE
  }

  private record ContactLookup(ContactStatus status, ContactClient.Contact contact) {}

  @Autowired
  public ReminderDispatcher(
      MongoReminderWorkQueue workQueue,
      ReminderSender sender,
      ContactClient contactClient,
      MongoPreferenceStore preferenceStore,
      MongoDeviceTokenStore deviceTokenStore,
      Clock clock,
      ReminderDispatchProperties properties,
      NotificationChannelSettings channelSettings,
      ReminderSlaMetrics slaMetrics,
      AppointmentStatusClient appointmentStatusClient) {
    this(
        workQueue,
        sender,
        contactClient,
        preferenceStore,
        deviceTokenStore,
        new NotificationTemplateRenderer(),
        new QuietHoursPolicy(),
        clock,
        properties,
        channelSettings,
        slaMetrics,
        appointmentStatusClient);
  }

  public ReminderDispatcher(
      MongoReminderWorkQueue workQueue,
      ReminderSender sender,
      ContactClient contactClient,
      MongoPreferenceStore preferenceStore,
      MongoDeviceTokenStore deviceTokenStore,
      NotificationTemplateRenderer templateRenderer,
      QuietHoursPolicy quietHoursPolicy,
      Clock clock,
      ReminderDispatchProperties properties) {
    this(
        workQueue,
        sender,
        contactClient,
        preferenceStore,
        deviceTokenStore,
        templateRenderer,
        quietHoursPolicy,
        clock,
        properties,
        NotificationChannelSettings.emailOnly(),
        null,
        null);
  }

  public ReminderDispatcher(
      MongoReminderWorkQueue workQueue,
      ReminderSender sender,
      ContactClient contactClient,
      MongoPreferenceStore preferenceStore,
      MongoDeviceTokenStore deviceTokenStore,
      NotificationTemplateRenderer templateRenderer,
      QuietHoursPolicy quietHoursPolicy,
      Clock clock,
      ReminderDispatchProperties properties,
      NotificationChannelSettings channelSettings,
      ReminderSlaMetrics slaMetrics) {
    this(
        workQueue,
        sender,
        contactClient,
        preferenceStore,
        deviceTokenStore,
        templateRenderer,
        quietHoursPolicy,
        clock,
        properties,
        channelSettings,
        slaMetrics,
        null);
  }

  public ReminderDispatcher(
      MongoReminderWorkQueue workQueue,
      ReminderSender sender,
      ContactClient contactClient,
      MongoPreferenceStore preferenceStore,
      MongoDeviceTokenStore deviceTokenStore,
      NotificationTemplateRenderer templateRenderer,
      QuietHoursPolicy quietHoursPolicy,
      Clock clock,
      ReminderDispatchProperties properties,
      NotificationChannelSettings channelSettings,
      ReminderSlaMetrics slaMetrics,
      AppointmentStatusClient appointmentStatusClient) {
    this.workQueue = workQueue;
    this.sender = sender;
    this.contactClient = contactClient;
    this.preferenceStore = preferenceStore;
    this.deviceTokenStore = deviceTokenStore;
    this.templateRenderer = templateRenderer;
    this.quietHoursPolicy = quietHoursPolicy;
    this.clock = clock;
    this.properties = properties;
    this.channelSettings =
        channelSettings == null ? NotificationChannelSettings.emailOnly() : channelSettings;
    this.slaMetrics = slaMetrics;
    this.appointmentStatusClient = appointmentStatusClient;
  }

  /**
   * Processes one claimed reminder document.
   *
   * <p>Appointment reminders expire according to message semantics (cancellation and
   * result-available notices never expire silently); closed appointments are retired before
   * transmission; quiet-hours reminders are deferred without resetting the SLA clock; missing
   * permitted destinations are recorded as terminal {@code not-deliverable}; eligible reminders are
   * rendered and handed to {@link ReminderSender#sendClaimed}.
   */
  public void dispatch(Document claimed) {
    Instant now = clock.instant();
    String reminderId = claimed.getString("_id");
    ReminderKind kind = parseKind(claimed.getString("kind"));

    if (kind == null) {
      LOG.warn("Expiring reminder {} with unknown kind", reminderId);
      expireAndCountMiss(claimed, now);
      return;
    }

    String subjectRef = claimed.getString("subjectRef");
    Instant appointmentStart = instantOf(claimed, "appointmentStart");

    // Revalidate appointment state for appointment reminders before doing any work (Finding 4 & 5).
    if (isAppointmentReminder(kind) && workQueue.isAppointmentClosed(subjectRef)) {
      cancelClosedAndCountMissIfOverdue(claimed, now);
      return;
    }

    if (isExpired(claimed, kind, appointmentStart, now)) {
      expireAndCountMiss(claimed, now);
      return;
    }

    String patientId = claimed.getString("patientId");
    Optional<NotificationPreferences> savedPreferences =
        patientId == null || patientId.isBlank()
            ? Optional.empty()
            : preferenceStore.find(patientId).map(MongoPreferenceStore.Stored::preferences);

    if (savedPreferences.isPresent()) {
      NotificationPreferences prefs = savedPreferences.get();
      Instant adjustedDueAt = quietHoursPolicy.adjustDueAt(now, kind.value(), prefs);
      if (adjustedDueAt.isAfter(now)) {
        if (appointmentStart != null && !adjustedDueAt.isBefore(appointmentStart)) {
          expireAndCountMiss(claimed, now);
        } else {
          // Finding 8: compute legitimate quiet-hours SLA baseline from the original milestone,
          // NOT from a late dispatch time. If operational delay pushed dispatch into quiet hours,
          // still defer to respect quiet hours while preserving the original SLA baseline.
          Instant original = originalScheduledAt(claimed);
          Instant slaBaseline =
              original == null
                  ? adjustedDueAt
                  : quietHoursPolicy.adjustDueAt(original, kind.value(), prefs);
          workQueue.deferClaim(claimed, adjustedDueAt, slaBaseline, now);
        }
        return;
      }
    }

    List<String> priority = channelSettings.resolveReminderPriority(savedPreferences);
    if (priority.isEmpty()) {
      markNotDeliverable(claimed, "channel-disabled", now);
      return;
    }

    boolean needsContact = priority.contains("email") || priority.contains("sms");
    ContactLookup contactLookup =
        needsContact
            ? lookupContact(reminderId, patientId)
            : new ContactLookup(ContactStatus.FOUND, null);

    Map<String, String> recipients = new LinkedHashMap<>();
    String invalidEmailReason = null;
    for (String ch : priority) {
      if ("push".equals(ch)) {
        if (patientId != null && !patientId.isBlank()) {
          deviceTokenStore
              .findLatestToken("Patient/" + patientId)
              .filter(t -> !t.isBlank())
              .ifPresent(token -> recipients.put("push", token));
        }
      } else if ("email".equals(ch) && contactLookup.status() == ContactStatus.FOUND) {
        String rawEmail = contactLookup.contact() == null ? null : contactLookup.contact().email();
        if (rawEmail != null && !rawEmail.isBlank()) {
          String trimmed = rawEmail.strip();
          if (isValidEmail(trimmed)) {
            recipients.put("email", trimmed);
          } else {
            invalidEmailReason = "invalid-email";
          }
        }
      } else if ("sms".equals(ch) && contactLookup.status() == ContactStatus.FOUND) {
        String rawPhone = contactLookup.contact() == null ? null : contactLookup.contact().phone();
        if (rawPhone != null && !rawPhone.isBlank()) {
          recipients.put("sms", rawPhone.strip());
        }
      }
    }

    if (recipients.isEmpty()) {
      if (needsContact && contactLookup.status() == ContactStatus.UNAVAILABLE) {
        // Finding 7: temporary clinical outage -> retryable backoff, not permanent failure.
        sender.recordContactUnavailable(claimed, priority.get(0));
        return;
      }
      if (needsContact && contactLookup.status() == ContactStatus.NOT_FOUND) {
        markNotDeliverable(claimed, "contact-not-found", now);
        return;
      }
      if (invalidEmailReason != null && priority.equals(List.of("email"))) {
        markNotDeliverable(claimed, invalidEmailReason, now);
        return;
      }
      String reason =
          priority.equals(List.of("email")) ? "missing-email" : "no-permitted-destination";
      markNotDeliverable(claimed, reason, now);
      return;
    }

    String locale = resolveLocale(savedPreferences, contactLookup.contact());
    String subject = subjectFor(claimed, kind, locale);
    String content = renderContent(claimed, kind, locale);

    sender.sendClaimed(
        claimed,
        priority,
        channel -> {
          String recipient = recipients.get(channel);
          if (recipient == null || recipient.isBlank()) {
            return null;
          }
          return new NotificationMessage(recipient, subject, content);
        },
        () ->
            revalidateBeforeTransmit(claimed, kind, subjectRef, appointmentStart, priority.get(0)));
  }

  private boolean revalidateBeforeTransmit(
      Document claimed,
      ReminderKind kind,
      String subjectRef,
      Instant appointmentStart,
      String primaryChannel) {
    if (!isAppointmentReminder(kind)) {
      return true;
    }
    Instant now = clock.instant();
    if (workQueue.isAppointmentClosed(subjectRef)) {
      cancelClosedAndCountMissIfOverdue(claimed, "appointment-closed", now);
      return false;
    }
    if (appointmentStart != null && !appointmentStart.isAfter(now)) {
      expireAndCountMiss(claimed, now);
      return false;
    }
    if (appointmentStatusClient != null) {
      UUID appointmentUuid = parseAppointmentUuid(subjectRef);
      if (appointmentUuid == null) {
        cancelClosedAndCountMissIfOverdue(claimed, "appointment-closed", now);
        return false;
      }
      Optional<AppointmentStatusClient.AppointmentStatus> live;
      try {
        live = appointmentStatusClient.findStatus(appointmentUuid);
      } catch (RuntimeException e) {
        LOG.warn(
            "Appointment status revalidation failed for reminder {}: {}",
            claimed.getString("_id"),
            e.getClass().getSimpleName());
        sender.recordTransientFailure(claimed, primaryChannel, "scheduling-unavailable");
        return false;
      }
      if (live.isEmpty() || !live.get().isOpen()) {
        cancelClosedAndCountMissIfOverdue(claimed, "appointment-closed", now);
        return false;
      }
      Instant liveStart = live.get().start();
      if (appointmentStart != null && liveStart != null && !liveStart.equals(appointmentStart)) {
        cancelClosedAndCountMissIfOverdue(claimed, "appointment-moved", now);
        return false;
      }
      if (liveStart != null && !liveStart.isAfter(now)) {
        expireAndCountMiss(claimed, now);
        return false;
      }
    }
    return true;
  }

  private static UUID parseAppointmentUuid(String subjectRef) {
    if (subjectRef == null || !subjectRef.startsWith("Appointment/")) {
      return null;
    }
    try {
      return UUID.fromString(subjectRef.substring("Appointment/".length()).strip());
    } catch (IllegalArgumentException e) {
      return null;
    }
  }

  private void cancelClosedAndCountMissIfOverdue(Document claimed, Instant now) {
    cancelClosedAndCountMissIfOverdue(claimed, "appointment-closed", now);
  }

  private void cancelClosedAndCountMissIfOverdue(Document claimed, String reason, Instant now) {
    if (workQueue.cancelClaimForClosedAppointment(claimed, reason, now)) {
      String slaOutcome = MongoReminderWorkQueue.recordedSlaOutcome(claimed);
      if ("missed".equals(slaOutcome) && slaMetrics != null) {
        slaMetrics.recordSla(claimed.getString("kind"), slaOutcome);
      }
    }
  }

  private void expireAndCountMiss(Document claimed, Instant now) {
    if (workQueue.expireClaim(claimed, now)) {
      String slaOutcome = MongoReminderWorkQueue.recordedSlaOutcome(claimed);
      if (slaOutcome != null && slaMetrics != null) {
        slaMetrics.recordSla(claimed.getString("kind"), slaOutcome);
      }
    }
  }

  private void markNotDeliverable(Document claimed, String reason, Instant now) {
    if (workQueue.markNotDeliverable(claimed, reason, now)) {
      if (slaMetrics != null) {
        slaMetrics.recordUndeliverable(claimed.getString("kind"), reason);
      }
      String slaOutcome = MongoReminderWorkQueue.recordedSlaOutcome(claimed);
      if (slaOutcome != null && slaMetrics != null) {
        slaMetrics.recordSla(claimed.getString("kind"), slaOutcome);
      }
    }
  }

  /**
   * Message-semantic expiry (Finding 4):
   *
   * <ul>
   *   <li>{@code CANCELLATION} and {@code RESULT_AVAILABLE}: never expire silently (late delivery
   *       counts as SLA missed).
   *   <li>{@code BOOKING_CONFIRMATION}: expire only when appointment has started (or is closed).
   *   <li>{@code T_24H}, {@code T_6H_RISK}, {@code T_2H}: expire when appointment has started or
   *       when {@code maxLateness} has elapsed since the expiry anchor ({@code manualRetryAt} if
   *       retried manually, else {@code scheduledAt}, else {@code dueAt}).
   * </ul>
   */
  private boolean isExpired(
      Document claimed, ReminderKind kind, Instant appointmentStart, Instant now) {
    if (kind == ReminderKind.CANCELLATION || kind == ReminderKind.RESULT_AVAILABLE) {
      return false;
    }

    if (appointmentStart != null && !appointmentStart.isAfter(now)) {
      return true;
    }

    if (kind == ReminderKind.BOOKING_CONFIRMATION) {
      return false;
    }

    Instant anchor = expiryAnchor(claimed);
    Duration maxLateness = properties.getMaxLateness();
    return anchor != null
        && maxLateness != null
        && !maxLateness.isNegative()
        && anchor.plus(maxLateness).isBefore(now);
  }

  private static boolean isAppointmentReminder(ReminderKind kind) {
    return kind == ReminderKind.BOOKING_CONFIRMATION
        || kind == ReminderKind.T_24H
        || kind == ReminderKind.T_6H_RISK
        || kind == ReminderKind.T_2H;
  }

  private ContactLookup lookupContact(String reminderId, String patientId) {
    if (patientId == null || patientId.isBlank()) {
      return new ContactLookup(ContactStatus.NOT_FOUND, null);
    }
    UUID patientUuid;
    try {
      patientUuid = UUID.fromString(patientId);
    } catch (IllegalArgumentException e) {
      LOG.warn("Skipping contact lookup for reminder {}: invalid patient id format", reminderId);
      return new ContactLookup(ContactStatus.NOT_FOUND, null);
    }
    try {
      Optional<ContactClient.Contact> found = contactClient.findContact(patientUuid);
      return found
          .map(c -> new ContactLookup(ContactStatus.FOUND, c))
          .orElseGet(() -> new ContactLookup(ContactStatus.NOT_FOUND, null));
    } catch (RuntimeException e) {
      // Never log exception messages: they could carry contact details or URLs.
      LOG.warn(
          "Contact lookup failed for reminder {}: {}", reminderId, e.getClass().getSimpleName());
      return new ContactLookup(ContactStatus.UNAVAILABLE, null);
    }
  }

  static boolean isValidEmail(String address) {
    if (address == null || address.isBlank() || address.length() > 254) {
      return false;
    }
    for (int i = 0; i < address.length(); i++) {
      char c = address.charAt(i);
      if (c <= 0x20 || c == 0x7F) {
        return false;
      }
    }
    int at = address.indexOf('@');
    if (at <= 0 || at != address.lastIndexOf('@') || at == address.length() - 1) {
      return false;
    }
    String domain = address.substring(at + 1);
    if (!domain.contains(".") || domain.startsWith(".") || domain.endsWith(".")) {
      return false;
    }
    try {
      InternetAddress parsed = new InternetAddress(address, true);
      parsed.validate();
      return address.equals(parsed.getAddress());
    } catch (AddressException e) {
      return false;
    }
  }

  private String resolveLocale(
      Optional<NotificationPreferences> savedPreferences, ContactClient.Contact contact) {
    if (savedPreferences.isPresent()) {
      return savedPreferences.get().locale();
    }
    if (contact != null && ("vi".equals(contact.locale()) || "en".equals(contact.locale()))) {
      return contact.locale();
    }
    return DEFAULT_LOCALE;
  }

  private String renderContent(Document claimed, ReminderKind kind, String locale) {
    boolean en = "en".equals(locale);
    Map<String, String> variables = new HashMap<>();
    Instant appointmentStart = instantOf(claimed, "appointmentStart");
    Instant previousStart = instantOf(claimed, "previousStart");

    variables.put("startTime", formatTime(appointmentStart, en));
    variables.put("previousStart", formatTime(previousStart, en));
    variables.put(
        "doctorName",
        singleLineOrDefault(
            claimed.getString("doctorName"), en ? "Assigned doctor" : "Bác sĩ phụ trách"));
    variables.put(
        "place",
        singleLineOrDefault(
            claimed.getString("place"),
            en ? "Check appointment details" : "Xem chi tiết lịch hẹn"));
    variables.put(
        "specialty",
        singleLineOrDefault(
            claimed.getString("specialty"),
            en ? "Check appointment details" : "Xem chi tiết lịch hẹn"));
    variables.put("manageLink", buildManageLink());

    if (kind == ReminderKind.BOOKING_CONFIRMATION
        && "reschedule".equals(claimed.getString("noticeType"))) {
      return templateRenderer.renderReschedule(locale, variables);
    }
    return templateRenderer.render(kind, locale, variables);
  }

  private String buildManageLink() {
    String base = properties.getManageBaseUrl().strip();
    while (base.endsWith("/")) {
      base = base.substring(0, base.length() - 1);
    }
    return base;
  }

  private static String subjectFor(Document claimed, ReminderKind kind, String locale) {
    boolean en = "en".equals(locale);
    if (kind == ReminderKind.BOOKING_CONFIRMATION
        && "reschedule".equals(claimed.getString("noticeType"))) {
      return en ? "Appointment rescheduled" : "Xác nhận thay đổi lịch hẹn";
    }
    return switch (kind) {
      case BOOKING_CONFIRMATION -> en ? "Appointment confirmed" : "Xác nhận lịch hẹn";
      case T_24H, T_6H_RISK, T_2H -> en ? "Appointment reminder" : "Nhắc lịch hẹn khám";
      case CANCELLATION -> en ? "Appointment cancelled" : "Thông báo hủy lịch hẹn";
      case RESULT_AVAILABLE -> en ? "New result available" : "Có kết quả khám mới";
    };
  }

  private static ReminderKind parseKind(String value) {
    if (value == null) {
      return null;
    }
    return Arrays.stream(ReminderKind.values())
        .filter(k -> k.value().equals(value))
        .findFirst()
        .orElse(null);
  }

  private static Instant instantOf(Document doc, String field) {
    return doc.get(field) instanceof Date date ? date.toInstant() : null;
  }

  private static Instant originalScheduledAt(Document doc) {
    Instant scheduled = instantOf(doc, "scheduledAt");
    return scheduled != null ? scheduled : instantOf(doc, "dueAt");
  }

  private static Instant expiryAnchor(Document doc) {
    Instant manualRetry = instantOf(doc, "manualRetryAt");
    if (manualRetry != null) {
      return manualRetry;
    }
    Instant slaScheduled = instantOf(doc, "slaScheduledAt");
    if (slaScheduled != null) {
      return slaScheduled;
    }
    return originalScheduledAt(doc);
  }

  private static String formatTime(Instant instant, boolean en) {
    if (instant == null) {
      return en ? "See appointment details" : "Xem chi tiết lịch hẹn";
    }
    return DISPLAY_TIME.format(instant);
  }

  private static String singleLineOrDefault(String value, String fallback) {
    if (value == null || value.isBlank()) {
      return fallback;
    }
    String sanitized = value.replaceAll("[\\x00-\\x1F\\x7F]+", " ").strip();
    return sanitized.isEmpty() ? fallback : sanitized;
  }
}
