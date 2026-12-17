package org.shp.identity.keycloak.change;

import org.keycloak.Config;
import org.keycloak.authentication.RequiredActionFactory;
import org.keycloak.authentication.RequiredActionProvider;
import org.keycloak.models.KeycloakSession;
import org.keycloak.models.KeycloakSessionFactory;

public class ChangeContactActionFactory implements RequiredActionFactory {
  public static final String ID = "shp-change-contact";
  private static final ChangeContactAction INSTANCE = new ChangeContactAction();

  @Override
  public RequiredActionProvider create(KeycloakSession session) {
    return INSTANCE;
  }

  @Override
  public String getDisplayText() {
    return "SHP: change phone number or email with a one-time code";
  }

  @Override
  public void init(Config.Scope config) {}

  @Override
  public void postInit(KeycloakSessionFactory factory) {}

  @Override
  public void close() {}

  @Override
  public String getId() {
    return ID;
  }
}
