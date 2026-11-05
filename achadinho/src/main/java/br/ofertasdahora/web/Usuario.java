package br.ofertasdahora.web;

import jakarta.servlet.http.HttpServletRequest;

import java.util.LinkedHashMap;
import java.util.Map;

/** Usuário logado (linha da tabela User) e as regras de perfil. */
public record Usuario(Map<String, Object> linha) {
    @SuppressWarnings("unchecked")
    public static Usuario de(HttpServletRequest req) {
        Object u = req.getAttribute("user");
        if (u == null) throw ErroHttp.naoAutenticado("Não autenticado.");
        return new Usuario((Map<String, Object>) u);
    }

    public String id() { return (String) linha.get("id"); }
    public String email() { return (String) linha.get("email"); }
    public String nome() { return (String) linha.get("name"); }
    public String perfil() { return String.valueOf(linha.get("role")); }

    public boolean admin() { return "MASTER".equals(perfil()) || "ADMIN".equals(perfil()); }

    public void exigeAdmin() {
        if (!admin()) throw ErroHttp.proibido("Somente administradores.");
    }

    /** O que o painel pode ver do usuário (nunca o hash da senha). */
    public static Map<String, Object> seguro(Map<String, Object> u) {
        Map<String, Object> m = new LinkedHashMap<>();
        for (String k : new String[]{"id", "name", "email", "role", "status", "createdAt"}) m.put(k, u.get(k));
        return m;
    }
}
