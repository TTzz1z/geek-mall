package com.geekmall.service;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.HttpHeaders;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.Arrays;
import java.util.Collections;
import java.util.Enumeration;
import java.util.Map;
import java.util.regex.Pattern;

final class ChatUpgradeFilter extends OncePerRequestFilter {
    static final String TICKET_ATTRIBUTE = ChatUpgradeFilter.class.getName() + ".ticket";
    private static final Pattern WS_KEY = Pattern.compile("[A-Za-z0-9+/]{21}[AQgw]==");
    private final ChatTickets tickets;

    ChatUpgradeFilter(ChatTickets tickets) {
        this.tickets = tickets;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        response.setHeader(HttpHeaders.CACHE_CONTROL, "no-store");
        if (ChatTicketController.PATH.equals(request.getRequestURI())) {
            chain.doFilter(request, response);
            return;
        }
        if (!ChatTickets.PATH.equals(request.getRequestURI()) || !actualUpgrade(request)) {
            response.setStatus(401);
            return;
        }
        try {
            request.setAttribute(TICKET_ATTRIBUTE,
                    tickets.redeem(request.getRequestURI(), ChatTicketController.origin(request), request.getQueryString()));
        } catch (ChatTickets.Failure e) {
            response.setStatus(e.status);
            return;
        }
        chain.doFilter(new HttpServletRequestWrapper(request) {
            @Override public String getQueryString() { return null; }
            @Override public String getParameter(String name) { return null; }
            @Override public String[] getParameterValues(String name) { return null; }
            @Override public Enumeration<String> getParameterNames() { return Collections.emptyEnumeration(); }
            @Override public Map<String, String[]> getParameterMap() { return Map.of(); }

            @Override public String getHeader(String name) {
                return HttpHeaders.AUTHORIZATION.equalsIgnoreCase(name) ? null : super.getHeader(name);
            }

            @Override public Enumeration<String> getHeaders(String name) {
                return HttpHeaders.AUTHORIZATION.equalsIgnoreCase(name)
                        ? Collections.emptyEnumeration() : super.getHeaders(name);
            }
        }, response);
    }

    private static boolean actualUpgrade(HttpServletRequest request) {
        String key = request.getHeader("Sec-WebSocket-Key");
        return "GET".equals(request.getMethod()) && "websocket".equalsIgnoreCase(request.getHeader(HttpHeaders.UPGRADE))
                && "13".equals(request.getHeader("Sec-WebSocket-Version")) && key != null && WS_KEY.matcher(key).matches()
                && Collections.list(request.getHeaders(HttpHeaders.CONNECTION)).stream()
                .flatMap(value -> Arrays.stream(value.split(",")))
                .map(String::strip).anyMatch("upgrade"::equalsIgnoreCase);
    }
}
