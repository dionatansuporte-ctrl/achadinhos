package br.ofertasdahora.util;

import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;

/** Chamadas HTTP às lojas e ao Telegram (java.net.http), com JSON por Jackson. */
public final class Http {
    public static final ObjectMapper JSON = new ObjectMapper();
    private static final HttpClient CLIENTE = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(15))
            .followRedirects(HttpClient.Redirect.NORMAL)
            .build();
    private static final HttpClient SEM_REDIRECT = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(15))
            .followRedirects(HttpClient.Redirect.NEVER)
            .build();

    private Http() {}

    public record Resposta(int status, String corpo, Map<String, java.util.List<String>> cabecalhos) {
        public boolean ok() { return status >= 200 && status < 300; }

        /** Corpo como objeto (Map/List) ou null se não for JSON. */
        public Object json() {
            if (corpo == null || corpo.isBlank()) return null;
            try { return JSON.readValue(corpo, Object.class); } catch (IOException e) { return null; }
        }

        @SuppressWarnings("unchecked")
        public Map<String, Object> mapa() {
            Object o = json();
            return o instanceof Map<?, ?> m ? (Map<String, Object>) m : Map.of();
        }

        public String cabecalho(String nome) {
            java.util.List<String> v = cabecalhos.get(nome.toLowerCase());
            return v == null || v.isEmpty() ? null : v.get(0);
        }
    }

    public static Resposta get(String url, Map<String, String> headers) {
        return envia("GET", url, null, null, headers, true, 30);
    }

    public static Resposta getSemRedirect(String url, Map<String, String> headers) {
        return envia("GET", url, null, null, headers, false, 20);
    }

    public static Resposta postJson(String url, Object corpo, Map<String, String> headers) {
        try {
            return envia("POST", url, JSON.writeValueAsString(corpo), "application/json", headers, true, 30);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    /** POST sem seguir redirecionamento (sessão do Mercado Livre: ir para o login é o sinal de sessão vencida). */
    public static Resposta postJsonSemRedirect(String url, Object corpo, Map<String, String> headers) {
        try {
            return envia("POST", url, JSON.writeValueAsString(corpo), "application/json", headers, false, 30);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    public static Resposta postTexto(String url, String corpo, String tipo, Map<String, String> headers) {
        return envia("POST", url, corpo, tipo, headers, true, 30);
    }

    public static Resposta postForm(String url, Map<String, String> campos, Map<String, String> headers) {
        StringBuilder sb = new StringBuilder();
        campos.forEach((k, v) -> {
            if (sb.length() > 0) sb.append('&');
            sb.append(java.net.URLEncoder.encode(k, StandardCharsets.UTF_8)).append('=').append(java.net.URLEncoder.encode(v == null ? "" : v, StandardCharsets.UTF_8));
        });
        return envia("POST", url, sb.toString(), "application/x-www-form-urlencoded", headers, true, 30);
    }

    private static Resposta envia(String metodo, String url, String corpo, String tipo, Map<String, String> headers, boolean redirect, int timeoutSeg) {
        try {
            HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(timeoutSeg));
            if (corpo == null) b.method(metodo, HttpRequest.BodyPublishers.noBody());
            else b.method(metodo, HttpRequest.BodyPublishers.ofString(corpo, StandardCharsets.UTF_8));
            if (tipo != null) b.header("content-type", tipo);
            if (headers != null) headers.forEach((k, v) -> { if (v != null) b.header(k, v); });
            if (headers == null || headers.keySet().stream().noneMatch(k -> k.equalsIgnoreCase("accept"))) b.header("accept", "application/json");
            HttpResponse<String> r = (redirect ? CLIENTE : SEM_REDIRECT).send(b.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            return new Resposta(r.statusCode(), r.body(), r.headers().map());
        } catch (IOException e) {
            throw new IllegalStateException("Falha de rede em " + URI.create(url).getHost() + ": " + e.getMessage(), e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Chamada interrompida.", e);
        }
    }

    public static String url(String s) { return java.net.URLEncoder.encode(s, StandardCharsets.UTF_8); }
}
