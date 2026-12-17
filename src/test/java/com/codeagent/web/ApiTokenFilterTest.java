package com.codeagent.web;

import com.codeagent.config.AppProps;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ApiTokenFilterTest {

    private static ApiTokenFilter filter(String token) {
        AppProps props = new AppProps();
        props.setAuthToken(token);
        return new ApiTokenFilter(props);
    }

    private static MockHttpServletResponse run(ApiTokenFilter f, MockHttpServletRequest req) throws Exception {
        MockHttpServletResponse resp = new MockHttpServletResponse();
        f.doFilter(req, resp, new MockFilterChain());
        return resp;
    }

    @Test
    void emptyTokenDisablesAuthEntirely() throws Exception {
        MockHttpServletRequest req = new MockHttpServletRequest("GET", "/api/sessions");
        MockHttpServletResponse resp = run(filter(""), req);
        assertEquals(200, resp.getStatus());
    }

    @Test
    void rejectsMissingOrWrongTokenAndAllowsBearer() throws Exception {
        ApiTokenFilter f = filter("s3cret-token");
        MockHttpServletRequest noTok = new MockHttpServletRequest("GET", "/api/sessions");
        MockHttpServletResponse r1 = run(f, noTok);
        assertEquals(401, r1.getStatus());
        assertTrue(r1.getContentAsString().contains("unauthorized"));

        MockHttpServletRequest wrong = new MockHttpServletRequest("GET", "/api/sessions");
        wrong.addHeader("Authorization", "Bearer nope");
        assertEquals(401, run(f, wrong).getStatus());

        MockHttpServletRequest ok = new MockHttpServletRequest("GET", "/api/sessions");
        ok.addHeader("Authorization", "Bearer s3cret-token");
        assertEquals(200, run(f, ok).getStatus());
    }

    @Test
    void healthStaticAndSseQueryTokenAreHandled() throws Exception {
        ApiTokenFilter f = filter("t0k");
        assertEquals(200, run(f, new MockHttpServletRequest("GET", "/api/health")).getStatus());
        assertEquals(200, run(f, new MockHttpServletRequest("GET", "/index.html")).getStatus());

        MockHttpServletRequest sse = new MockHttpServletRequest("GET", "/api/sessions/s1/events");
        sse.setQueryString("token=t0k");
        sse.addParameter("token", "t0k");
        assertEquals(200, run(f, sse).getStatus());

        MockHttpServletRequest badSse = new MockHttpServletRequest("GET", "/api/sessions/s1/events");
        badSse.addParameter("token", "bad");
        assertEquals(401, run(f, badSse).getStatus());
    }
}
