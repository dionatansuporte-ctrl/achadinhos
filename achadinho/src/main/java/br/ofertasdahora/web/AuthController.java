package br.ofertasdahora.web;

import br.ofertasdahora.auth.Sessoes;
import br.ofertasdahora.config.DotEnv;
import br.ofertasdahora.config.Email;
import br.ofertasdahora.db.Db;
import br.ofertasdahora.util.Hex;
import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.security.SecureRandom;
import java.time.Instant;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Cadastro, login, logout, minha conta e "esqueci a senha" (mesmas rotas e respostas do sistema em Node). */
@RestController
public class AuthController {
    private static final Logger log = LoggerFactory.getLogger(AuthController.class);
    private static final int RESET_MINUTOS = 15;
    private static final SecureRandom RANDOM = new SecureRandom();

    private final LimiteDeTentativas loginLimite = new LimiteDeTentativas(10, 15 * 60_000);   // por IP+e-mail
    private final LimiteDeTentativas loginIpLimite = new LimiteDeTentativas(30, 15 * 60_000); // por IP
    private final LimiteDeTentativas esqueciLimite = new LimiteDeTentativas(5, 60 * 60_000);
    private final LimiteDeTentativas resetLimite = new LimiteDeTentativas(20, 15 * 60_000);

    private final Db db;
    private final Sessoes sessoes;
    private final Email email;

    public AuthController(Db db, Sessoes sessoes, Email email) {
        this.db = db;
        this.sessoes = sessoes;
        this.email = email;
    }

    private static String ip(HttpServletRequest req) { return req.getRemoteAddr(); }
    private static String webUrl() { return DotEnv.get("WEB_URL", "http://127.0.0.1:3333"); }

    @GetMapping("/health")
    public Map<String, Object> health() { return Map.of("ok", true, "service", "ofertasdahora-api"); }

    @PostMapping("/api/auth/register")
    public ResponseEntity<Map<String, Object>> cadastro(@RequestBody(required = false) Map<String, Object> corpo) {
        Corpo b = new Corpo(corpo);
        String nome = b.obrigatorio("name", 2, 200);
        String mail = b.email("email", true);
        String senha = b.texto("password");
        if (senha == null || senha.length() < 8) throw ErroHttp.invalido("A senha deve ter pelo menos 8 caracteres.");
        if (db.um("SELECT id FROM \"User\" WHERE email = :p0", mail).isPresent()) throw ErroHttp.conflito("E-mail já cadastrado.");

        // Primeira conta do sistema vira MASTER e entra direto; as demais esperam aprovação em Usuários.
        boolean primeira = db.numero("SELECT count(*) FROM \"User\"") == 0;
        Instant agora = Instant.now();
        Map<String, Object> u = new LinkedHashMap<>();
        u.put("email", mail);
        u.put("name", nome);
        u.put("passwordHash", sessoes.hashSenha(senha));
        u.put("role", primeira ? "MASTER" : "OPERATOR");
        u.put("status", primeira ? "ACTIVE" : "PENDING");
        u.put("approvedAt", primeira ? agora : null);
        u.put("createdAt", agora);
        u.put("updatedAt", agora);
        String id = db.insere("User", u);
        for (String[] loja : new String[][]{{"SHOPEE", "Shopee"}, {"MERCADO_LIVRE", "Mercado Livre"}, {"AMAZON", "Amazon Associados"}}) {
            db.insere("AffiliateAccount", Map.of("userId", id, "marketplace", loja[0], "displayName", loja[1], "createdAt", agora, "updatedAt", agora));
        }
        Map<String, Object> criado = db.um("SELECT * FROM \"User\" WHERE id = :p0", id).orElseThrow();
        if (primeira) {
            return ResponseEntity.status(201).body(Map.of("token", sessoes.abre(id), "user", Usuario.seguro(criado)));
        }
        // Avisa os administradores por e-mail (se o SMTP estiver configurado). É só aviso: erro não impede o cadastro.
        try {
            if (email.configurado()) {
                for (Map<String, Object> a : db.lista("SELECT email FROM \"User\" WHERE role IN ('MASTER','ADMIN') AND status = 'ACTIVE'")) {
                    try {
                        email.envia((String) a.get("email"), "Novo cadastro aguardando aprovação · Robô de Ofertas 2.0",
                                nome + " (" + mail + ") pediu acesso ao Robô de Ofertas 2.0.\n\nAprove ou recuse em: " + webUrl() + "/users");
                    } catch (RuntimeException ignorado) { /* aviso opcional */ }
                }
            }
        } catch (RuntimeException ignorado) { /* aviso opcional */ }
        return ResponseEntity.status(201).body(Map.of("pending", true, "message",
                "Cadastro enviado! Assim que um administrador aprovar, você poderá entrar. Você recebe um e-mail quando isso acontecer."));
    }

    @PostMapping("/api/auth/login")
    public Map<String, Object> login(@RequestBody(required = false) Map<String, Object> corpo, HttpServletRequest req) {
        Corpo b = new Corpo(corpo);
        String mail = b.email("email", true);
        String senha = b.texto("password");
        if (senha == null) throw ErroHttp.invalido("Informe a senha.");
        String ip = ip(req), chave = ip + "|" + mail;
        int espera = Math.max(loginLimite.bloqueado(chave), loginIpLimite.bloqueado(ip));
        if (espera > 0) throw LimiteDeTentativas.muitasTentativas(espera);
        Map<String, Object> u = db.um("SELECT * FROM \"User\" WHERE email = :p0", mail).orElse(null);
        // E-mail sem conta também passa pelo bcrypt (hash fixo), para o tempo de resposta não revelar quem tem conta.
        boolean ok = sessoes.confereSenha(senha, u == null ? null : (String) u.get("passwordHash"));
        if (u == null || !ok) {
            loginLimite.registrar(chave);
            loginIpLimite.registrar(ip);
            throw ErroHttp.naoAutenticado("E-mail ou senha inválidos.");
        }
        loginLimite.limpar(chave);
        if ("PENDING".equals(u.get("status"))) throw ErroHttp.proibido("Seu cadastro ainda não foi aprovado. Aguarde a liberação do administrador.");
        if ("BLOCKED".equals(u.get("status"))) throw ErroHttp.proibido("Seu acesso foi bloqueado. Fale com o administrador.");
        return Map.of("token", sessoes.abre((String) u.get("id")), "user", Usuario.seguro(u));
    }

    @PostMapping("/api/auth/logout")
    public Map<String, Object> logout(HttpServletRequest req) {
        String h = req.getHeader("Authorization");
        if (h != null && h.startsWith("Bearer ")) sessoes.encerraPeloToken(h.substring(7));
        return Map.of("ok", true);
    }

    @GetMapping("/api/me")
    public Map<String, Object> eu(HttpServletRequest req) {
        return Map.of("user", Usuario.seguro(Usuario.de(req).linha()));
    }

    /** Minha conta: nome, e-mail e senha. Trocar e-mail ou senha exige a senha atual. */
    @PatchMapping("/api/me")
    public Map<String, Object> atualizaEu(@RequestBody(required = false) Map<String, Object> corpo, HttpServletRequest req) {
        Corpo b = new Corpo(corpo);
        String nome = b.opcional("name", 2, 80);
        String mail = b.email("email", false);
        String atual = b.texto("currentPassword");
        String nova = b.texto("newPassword");
        if (nova != null && (nova.length() < 8 || nova.length() > 128)) throw ErroHttp.invalido("A senha deve ter entre 8 e 128 caracteres.");
        String id = Usuario.de(req).id();
        Map<String, Object> u = db.um("SELECT * FROM \"User\" WHERE id = :p0", id).orElseThrow(() -> ErroHttp.naoEncontrado("Usuário não encontrado."));
        boolean sensivel = (mail != null && !mail.equals(u.get("email"))) || nova != null;
        if (sensivel && (atual == null || !sessoes.confereSenha(atual, (String) u.get("passwordHash")))) throw ErroHttp.naoAutenticado("Senha atual incorreta.");
        if (mail != null && !mail.equals(u.get("email")) && db.um("SELECT id FROM \"User\" WHERE email = :p0", mail).isPresent()) {
            throw ErroHttp.conflito("Já existe uma conta com esse e-mail.");
        }
        Map<String, Object> dados = new LinkedHashMap<>();
        if (nome != null) dados.put("name", nome);
        if (mail != null) dados.put("email", mail);
        if (nova != null) dados.put("passwordHash", sessoes.hashSenha(nova));
        dados.put("updatedAt", Instant.now());
        db.atualiza("User", id, dados);
        String token = null;
        if (nova != null) { // derruba os outros logins
            sessoes.encerraTodas(id);
            token = sessoes.abre(id);
        }
        Map<String, Object> r = new HashMap<>();
        r.put("user", Usuario.seguro(db.um("SELECT * FROM \"User\" WHERE id = :p0", id).orElseThrow()));
        if (token != null) r.put("token", token);
        return r;
    }

    private static String resetHash(String userId, String codigo) { return Hex.sha256(userId + ":" + codigo); }

    /** Esqueci a senha: código de 6 dígitos por e-mail, válido por 15 min, uso único, 5 tentativas. */
    @PostMapping("/api/auth/forgot")
    public ResponseEntity<Map<String, Object>> esqueci(@RequestBody(required = false) Map<String, Object> corpo, HttpServletRequest req) {
        String mail = new Corpo(corpo).email("email", true);
        String fk = "mail|" + mail, fip = "ip|" + ip(req);
        int espera = Math.max(esqueciLimite.bloqueado(fk), esqueciLimite.bloqueado(fip));
        if (espera > 0) throw LimiteDeTentativas.muitasTentativas(espera);
        esqueciLimite.registrar(fk);
        esqueciLimite.registrar(fip);
        if (!email.configurado()) throw new ErroHttp(503, "Envio de e-mail não configurado. Peça ao administrador para preencher o SMTP em Configurações.");
        // Resposta igual com ou sem conta, para não revelar quais e-mails existem.
        Map<String, Object> u = db.um("SELECT * FROM \"User\" WHERE email = :p0", mail).orElse(null);
        if (u != null) {
            String id = (String) u.get("id");
            String codigo = String.format("%06d", RANDOM.nextInt(1_000_000));
            db.executa("DELETE FROM \"OAuthState\" WHERE provider = 'PASSWORD_RESET' AND \"userId\" = :p0", id);
            db.insere("OAuthState", Map.of("provider", "PASSWORD_RESET", "userId", id, "stateHash", resetHash(id, codigo),
                    "codeVerifier", "0", "expiresAt", Instant.now().plusSeconds(RESET_MINUTOS * 60L), "createdAt", Instant.now()));
            try {
                email.enviaCodigoDeSenha((String) u.get("email"), codigo, RESET_MINUTOS);
            } catch (RuntimeException e) {
                log.error("E-mail de recuperação: {}", e.getMessage());
                throw new ErroHttp(502, "Não foi possível enviar o e-mail. Confira o SMTP em Configurações.");
            }
        }
        return ResponseEntity.ok(Map.of("ok", true, "message", "Se existir uma conta com esse e-mail, enviamos um código válido por " + RESET_MINUTOS + " minutos."));
    }

    @PostMapping("/api/auth/reset")
    public Map<String, Object> reset(@RequestBody(required = false) Map<String, Object> corpo, HttpServletRequest req) {
        Corpo b = new Corpo(corpo);
        String mail = b.email("email", true);
        String codigo = b.textoAparado("code");
        if (codigo == null || !codigo.matches("\\d{6}")) throw ErroHttp.invalido("Código de 6 dígitos.");
        String senha = b.texto("password");
        if (senha == null || senha.length() < 8 || senha.length() > 128) throw ErroHttp.invalido("A senha deve ter entre 8 e 128 caracteres.");
        String rip = ip(req);
        int espera = resetLimite.bloqueado(rip);
        if (espera > 0) throw LimiteDeTentativas.muitasTentativas(espera);
        resetLimite.registrar(rip);
        ErroHttp invalido = ErroHttp.invalido("Código inválido ou expirado. Peça um novo.");
        Map<String, Object> u = db.um("SELECT * FROM \"User\" WHERE email = :p0", mail).orElseThrow(() -> invalido);
        String id = (String) u.get("id");
        Map<String, Object> st = db.um("""
                SELECT * FROM "OAuthState" WHERE provider = 'PASSWORD_RESET' AND "userId" = :p0 AND "consumedAt" IS NULL AND "expiresAt" > :p1
                ORDER BY "createdAt" DESC LIMIT 1""", id, Instant.now()).orElseThrow(() -> invalido);
        String stId = (String) st.get("id");
        if (!resetHash(id, codigo).equals(st.get("stateHash"))) {
            int tentativas = 1;
            try { tentativas = Integer.parseInt(String.valueOf(st.get("codeVerifier"))) + 1; } catch (NumberFormatException ignorado) { }
            Map<String, Object> d = new LinkedHashMap<>();
            d.put("codeVerifier", String.valueOf(tentativas));
            if (tentativas >= 5) d.put("consumedAt", Instant.now());
            db.atualiza("OAuthState", stId, d);
            throw invalido;
        }
        db.atualiza("OAuthState", stId, Map.of("consumedAt", Instant.now()));
        db.atualiza("User", id, Map.of("passwordHash", sessoes.hashSenha(senha), "updatedAt", Instant.now()));
        sessoes.encerraTodas(id);
        return Map.of("token", sessoes.abre(id), "user", Usuario.seguro(u));
    }

    /** Teste do SMTP: manda um e-mail para o próprio usuário logado. */
    @PostMapping("/api/settings/email-test")
    public Map<String, Object> testeEmail(HttpServletRequest req) {
        Usuario u = Usuario.de(req);
        try {
            email.envia(u.email(), "Teste de e-mail · Robô de Ofertas 2.0", "Se você recebeu isto, o SMTP está funcionando.");
        } catch (RuntimeException e) {
            throw new ErroHttp(502, e.getMessage());
        }
        return Map.of("ok", true, "message", "E-mail de teste enviado para " + u.email() + ".");
    }

    // ---------- Usuários: aprovação de acesso ----------

    @GetMapping("/api/users/summary")
    public Map<String, Object> resumoUsuarios(HttpServletRequest req) {
        if (!Usuario.de(req).admin()) return Map.of("canManage", false, "pending", 0);
        return Map.of("canManage", true, "pending", db.numero("SELECT count(*) FROM \"User\" WHERE status = 'PENDING'"));
    }

    private static final String CAMPOS_USUARIO = "id, name, email, role, status, \"approvedAt\", \"createdAt\"";

    @GetMapping("/api/users")
    public List<Map<String, Object>> usuarios(HttpServletRequest req) {
        Usuario.de(req).exigeAdmin();
        // PENDING primeiro na tela, depois os mais novos.
        return db.lista("SELECT " + CAMPOS_USUARIO + " FROM \"User\" ORDER BY (status = 'PENDING') DESC, status, \"createdAt\" DESC");
    }

    @PatchMapping("/api/users/{id}")
    public Map<String, Object> alteraUsuario(@PathVariable String id, @RequestBody(required = false) Map<String, Object> corpo, HttpServletRequest req) {
        Usuario eu = Usuario.de(req);
        eu.exigeAdmin();
        Corpo b = new Corpo(corpo);
        String status = b.textoAparado("status"), perfil = b.textoAparado("role");
        if (status != null && !List.of("ACTIVE", "BLOCKED", "PENDING").contains(status)) throw ErroHttp.invalido("Status inválido.");
        if (perfil != null && !List.of("MASTER", "ADMIN", "OPERATOR").contains(perfil)) throw ErroHttp.invalido("Perfil inválido.");
        Map<String, Object> alvo = db.um("SELECT * FROM \"User\" WHERE id = :p0", id).orElseThrow(() -> ErroHttp.naoEncontrado("Usuário não encontrado."));
        if (id.equals(eu.id()) && status != null && !"ACTIVE".equals(status)) throw ErroHttp.invalido("Você não pode bloquear a própria conta.");
        if ("MASTER".equals(alvo.get("role")) && !"MASTER".equals(eu.perfil())) throw ErroHttp.proibido("Só o usuário MASTER pode alterar outro MASTER.");
        if (perfil != null && !"MASTER".equals(eu.perfil())) throw ErroHttp.proibido("Só o usuário MASTER altera perfis.");
        // O MASTER não muda o próprio perfil: o sistema ficaria sem MASTER e ninguém mais alteraria perfis.
        if (perfil != null && id.equals(eu.id()) && !perfil.equals(eu.perfil())) throw ErroHttp.invalido("Você não pode mudar o seu próprio perfil.");
        Map<String, Object> d = new LinkedHashMap<>();
        if (status != null) {
            d.put("status", status);
            if ("ACTIVE".equals(status) && !"ACTIVE".equals(alvo.get("status"))) d.put("approvedAt", Instant.now());
        }
        if (perfil != null) d.put("role", perfil);
        d.put("updatedAt", Instant.now());
        db.atualiza("User", id, d);
        if (status != null && !"ACTIVE".equals(status)) sessoes.encerraTodas(id); // derruba quem foi bloqueado
        if ("ACTIVE".equals(status) && "PENDING".equals(alvo.get("status"))) {
            try {
                if (email.configurado()) {
                    Object n = alvo.get("name");
                    email.envia((String) alvo.get("email"), "Seu acesso foi aprovado · Robô de Ofertas 2.0",
                            "Olá" + (n != null ? ", " + n : "") + "! Seu cadastro no Robô de Ofertas 2.0 foi aprovado.\n\nEntre em: " + webUrl());
                }
            } catch (RuntimeException ignorado) { /* aviso opcional */ }
        }
        return db.um("SELECT " + CAMPOS_USUARIO + " FROM \"User\" WHERE id = :p0", id).orElseThrow();
    }

    @DeleteMapping("/api/users/{id}")
    public Map<String, Object> excluiUsuario(@PathVariable String id, HttpServletRequest req) {
        Usuario eu = Usuario.de(req);
        eu.exigeAdmin();
        Map<String, Object> alvo = db.um("SELECT * FROM \"User\" WHERE id = :p0", id).orElseThrow(() -> ErroHttp.naoEncontrado("Usuário não encontrado."));
        if (id.equals(eu.id())) throw ErroHttp.invalido("Você não pode excluir a própria conta.");
        if ("MASTER".equals(alvo.get("role"))) throw ErroHttp.proibido("O usuário MASTER não pode ser excluído.");
        db.executa("DELETE FROM \"User\" WHERE id = :p0", id);
        return Map.of("ok", true);
    }
}
