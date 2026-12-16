package org.shp.web.authz;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Require matrix-based authorization + audit EVERY decision (allow, deny) and processing errors.
 * One line per endpoint, for example {@code @RequireShpAuthz(resource = "Appointment", action =
 * "cancel", context = "appointmentFacts")}.
 */
@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.METHOD)
public @interface RequireShpAuthz {
  /** Resource name in matrix.yaml. */
  String resource();

  /** Action in matrix.yaml. */
  String action();

  /** Optional audit action mapping; authorization still uses {@link #action()}. */
  String auditAction() default "";

  /**
   * Name of the {@link ResourceContextResolver} bean that looks up resource facts; empty = no
   * facts.
   */
  String context() default "";

  /**
   * true: denial returns 404 (does not reveal existence, 07 §4); the audit still records denied.
   */
  boolean denyAsNotFound() default false;

  /**
   * true: a clinician refused only for lack of a care relationship gets 403 {@code
   * break-glass-required} (07 §4, 15 §5), also when {@link #denyAsNotFound()} is set. Only for
   * reads that a break-glass rule of the matrix unlocks.
   */
  boolean breakGlassRequired() default false;
}
