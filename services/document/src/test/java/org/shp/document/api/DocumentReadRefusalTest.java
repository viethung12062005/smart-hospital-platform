package org.shp.document.api;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.hamcrest.Matchers;
import org.junit.jupiter.api.Test;
import org.shp.web.errors.ShpException;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.servlet.HandlerInterceptor;

/** What the caller sees when the authorization interceptor refuses D3 or D4 (07 §4, 15 §5). */
class DocumentReadRefusalTest {
  private static final String BY_ID =
      "/fhir/DocumentReference/0192f8a4-6c1e-7b2a-9f00-1a2b3c4d5e31";
  private static final String SEARCH = "/fhir/DocumentReference";

  private static MockMvc refusingWith(String code) {
    var refuse =
        new HandlerInterceptor() {
          @Override
          public boolean preHandle(
              HttpServletRequest req, HttpServletResponse res, Object handler) {
            throw new ShpException(code);
          }
        };
    return MockMvcBuilders.standaloneSetup(new DocumentReadController(null, null))
        .addInterceptors(refuse)
        .build();
  }

  private static void expect(String refusal, String path, int status, String code)
      throws Exception {
    refusingWith(refusal)
        .perform(get(path))
        .andExpect(status().is(status))
        .andExpect(content().string(Matchers.containsString("\"" + code + "\"")));
  }

  @Test
  void aDoctorWithoutCareIsToldToBreakTheGlass() throws Exception {
    expect("no-care-relationship", BY_ID, 403, "break-glass-required");
    expect("no-care-relationship", SEARCH, 403, "break-glass-required");
  }

  @Test
  void anyOtherRefusalOfAReadByIdDoesNotRevealTheDocument() throws Exception {
    expect("forbidden", BY_ID, 404, "not-found");
    expect("not-found", BY_ID, 404, "not-found");
  }

  @Test
  void anyOtherRefusalOfASearchStaysAsItIs() throws Exception {
    expect("forbidden", SEARCH, 403, "forbidden");
  }
}
