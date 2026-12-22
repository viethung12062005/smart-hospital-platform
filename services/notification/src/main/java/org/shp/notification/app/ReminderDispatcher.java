package org.shp.notification.app;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.Arrays;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.bson.Document;
import org.shp.notification.config.ReminderDispatchProperties;
import org.shp.notification.domain.NotificationPreferences;
import org.shp.notification.domain.QuietHoursPolicy;
import org.shp.notification.domain.ReminderKind;
import org.shp.notification.infra.MongoDeviceTokenStore;
import org.shp.notification.infra.MongoPreferenceStore;
import org.shp.notification.infra.MongoReminderWorkQueue;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

/**
 * Prepares and dispatches one already-claimed reminder through {@link ReminderSender}.
 *
 * <p>Applies backlog expiry rules, patient preferences (channel priority, language, quiet hours),
 * transient contact/device lookup, and template rendering. Contact details and rendered content
 * stay in memory only and are never written to MongoDB or logs.
 */
@Service
public class ReminderDispatcher {

  private static final Logger LOG = LoggerFactory.getLogger(ReminderDispatcher.class);

  private static final List<String> DEFAULT_CHANNELS = List.of("push", "email", "sms");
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

  @Autowired
  public ReminderDispatcher(
      MongoReminderWorkQueue workQueue,
      ReminderSender sender,
      ContactClient contactClient,
      MongoPreferenceStore preferenceStore,
      MongoDeviceTokenStore deviceTokenStore,
      Clock clock,
      ReminderDispatchProperties properties) {
    this(
        workQueue,
        sender,
        contactClient,
        preferenceStore,
        deviceTokenStore,
        new NotificationTemplateRenderer(),
        new QuietHoursPolicy(),
        clock,
        properties);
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
    this.workQueue = workQueue;
    this.sender = sender;
    this.contactClient = contactClient;
    this.preferenceStore = preferenceStore;
    this.deviceTokenStore = deviceTokenStore;
    this.templateRenderer = templateRenderer;
    this.quietHoursPolicy = quietHoursPolicy;
    this.clock = clock;
    this.properties = properties;
  }

  /**
   * Processes one claimed reminder document.
   *
   * <p>Expired reminders are closed as {@code cancelled} ({@code cancelReason = "expired"}) and not
   * sent; quiet-hours reminders are deferred back to {@code scheduled}; eligible reminders are
   * rendered and handed to {@link ReminderSender#sendClaimed}.
   */
  public void dispatch(Document claimed) {
    Instant now = clock.instant();
    String reminderId = claimed.getString("_id");
    ReminderKind kind = parseKind(claimed.getString("kind"));

    if (kind == null) {
      LOG.warn("Expiring reminder {} with unknown kind", reminderId);
      workQueue.expireClaim(claimed, now);
      return;
    }

    Instant appointmentStart = instantOf(claimed, "appointmentStart");
    if (isExpired(claimed, kind, appointmentStart, now)) {
      workQueue.expireClaim(claimed, now);
      return;
    }

    String patientId = claimed.getString("patientId");
    Optional<NotificationPreferences> savedPreferences =
        patientId == null || patientId.isBlank()
            ? Optional.empty()
            : preferenceStore.find(patientId).map(MongoPreferenceStore.Stored::preferences);

    if (savedPreferences.isPresent()) {
      Instant adjustedDueAt =
          quietHoursPolicy.adjustDueAt(now, kind.value(), savedPreferences.get());
      if (adjustedDueAt.isAfter(now)) {
        if (appointmentStart != null && !adjustedDueAt.isBefore(appointmentStart)) {
          workQueue.expireClaim(claimed, now);
        } else {
          workQueue.deferClaim(claimed, adjustedDueAt, now);
        }
        return;
      }
    }

    List<String> priority =
        savedPreferences.map(NotificationPreferences::channels).orElse(DEFAULT_CHANNELS);

    AtomicBoolean contactLoaded = new AtomicBoolean(false);
    AtomicReference<Optional<ContactClient.Contact>> contactRef =
        new AtomicReference<>(Optional.empty());

    java.util.function.Supplier<Optional<ContactClient.Contact>> resolveContact =
        () -> {
          if (contactLoaded.compareAndSet(false, true)) {
            contactRef.set(lookupContact(reminderId, patientId));
          }
          return contactRef.get();
        };

    String locale = resolveLocale(savedPreferences, resolveContact);
    String subject = subjectFor(claimed, kind, locale);
    String content = renderContent(claimed, kind, locale);

    sender.sendClaimed(
        claimed,
        priority,
        channel -> {
          String recipient = resolveRecipient(channel, patientId, resolveContact);
          if (recipient == null || recipient.isBlank()) {
            return null;
          }
          return new NotificationMessage(recipient, subject, content);
        });
  }

  private boolean isExpired(
      Document claimed, ReminderKind kind, Instant appointmentStart, Instant now) {
    if (isAppointmentReminder(kind) && appointmentStart != null && !appointmentStart.isAfter(now)) {
      return true;
    }

    Instant scheduledAt = scheduledAt(claimed);
    Duration maxLateness = properties.getMaxLateness();
    return scheduledAt != null
        && maxLateness != null
        && !maxLateness.isNegative()
        && scheduledAt.plus(maxLateness).isBefore(now);
  }

  private static boolean isAppointmentReminder(ReminderKind kind) {
    return kind == ReminderKind.BOOKING_CONFIRMATION
        || kind == ReminderKind.T_24H
        || kind == ReminderKind.T_6H_RISK
        || kind == ReminderKind.T_2H;
  }

  private Optional<ContactClient.Contact> lookupContact(String reminderId, String patientId) {
    if (patientId == null || patientId.isBlank()) {
      return Optional.empty();
    }
    UUID patientUuid;
    try {
      patientUuid = UUID.fromString(patientId);
    } catch (IllegalArgumentException e) {
      LOG.warn("Skipping contact lookup for reminder {}: invalid patient id format", reminderId);
      return Optional.empty();
    }
    try {
      return contactClient.findContact(patientUuid);
    } catch (RuntimeException e) {
      // Never log exception messages: they could carry contact details or URLs.
      LOG.warn(
          "Contact lookup failed for reminder {}: {}", reminderId, e.getClass().getSimpleName());
      return Optional.empty();
    }
  }

  private String resolveRecipient(
      String channel,
      String patientId,
      java.util.function.Supplier<Optional<ContactClient.Contact>> resolveContact) {
    return switch (channel) {
      case "push" ->
          (patientId == null || patientId.isBlank())
              ? null
              : deviceTokenStore.findLatestToken("Patient/" + patientId).orElse(null);
      case "email" -> resolveContact.get().map(ContactClient.Contact::email).orElse(null);
      case "sms" -> resolveContact.get().map(ContactClient.Contact::phone).orElse(null);
      default -> null;
    };
  }

  private String resolveLocale(
      Optional<NotificationPreferences> savedPreferences,
      java.util.function.Supplier<Optional<ContactClient.Contact>> resolveContact) {
    if (savedPreferences.isPresent()) {
      return savedPreferences.get().locale();
    }
    Optional<String> contactLocale =
        resolveContact
            .get()
            .map(ContactClient.Contact::locale)
            .filter(loc -> "vi".equals(loc) || "en".equals(loc));
    return contactLocale.orElse(DEFAULT_LOCALE);
  }

  private String renderContent(Document claimed, ReminderKind kind, String locale) {
    Map<String, String> variables = new HashMap<>();
    Instant appointmentStart = instantOf(claimed, "appointmentStart");
    Instant previousStart = instantOf(claimed, "previousStart");

    variables.put("startTime", formatTime(appointmentStart));
    variables.put("previousStart", formatTime(previousStart));
    variables.put(
        "doctorName",
        nonBlankOrDefault(
            claimed.getString("doctorName"),
            "en".equals(locale) ? "Your assigned doctor" : "Bác sĩ phụ trách"));
    variables.put(
        "place",
        nonBlankOrDefault(
            claimed.getString("place"),
            "en".equals(locale) ? "Smart Hospital" : "Bệnh viện Smart Hospital"));
    variables.put(
        "specialty",
        nonBlankOrDefault(
            claimed.getString("specialty"), "en".equals(locale) ? "General" : "Đa khoa"));
    variables.put("manageLink", buildManageLink(claimed.getString("subjectRef")));

    if (kind == ReminderKind.BOOKING_CONFIRMATION
        && "reschedule".equals(claimed.getString("noticeType"))) {
      return templateRenderer.renderReschedule(locale, variables);
    }
    return templateRenderer.render(kind, locale, variables);
  }

  private String buildManageLink(String subjectRef) {
    String base = properties.getManageBaseUrl();
    if (base.endsWith("/")) {
      base = base.substring(0, base.length() - 1);
    }
    if (subjectRef != null && subjectRef.startsWith("Appointment/")) {
      String appointmentId = subjectRef.substring("Appointment/".length());
      if (!appointmentId.isBlank()) {
        return base + "/" + appointmentId;
      }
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

  private static Instant scheduledAt(Document doc) {
    Instant scheduled = instantOf(doc, "scheduledAt");
    return scheduled != null ? scheduled : instantOf(doc, "dueAt");
  }

  private static String formatTime(Instant instant) {
    return instant == null ? "N/A" : DISPLAY_TIME.format(instant);
  }

  private static String nonBlankOrDefault(String value, String fallback) {
    return (value != null && !value.isBlank()) ? value : fallback;
  }
}
