package org.shp.notification.app;

import java.util.List;

/**
 * Resolves the currently authorized recipients of a break-glass alert.
 *
 * <p>Returns opaque recipient references, never email addresses or device tokens.
 */
@FunctionalInterface
public interface DpoRecipientDirectory {

  List<String> activeRecipients();
}
