package br.ofertasdahora.lojas;

import br.ofertasdahora.config.DotEnv;
import br.ofertasdahora.util.Http;
import br.ofertasdahora.util.Texto;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.*;

/**
 * Árvore de categorias do Mercado Livre para o campo "Digite um nicho": "infantil" -> todas as categorias ligadas.
 * /categories/{id} é público; a raiz dá 403 sem token, então a lista de raízes é fixa. Montada em segundo plano
 * e guardada em apps/api/.cache/ml-categories.json (mesmo arquivo do sistema em Node) por 7 dias.
 */
@Service
public class MlCategorias {
    private static final Logger log = LoggerFactory.getLogger(MlCategorias.class);
    private static final String API = "https://api.mercadolibre.com";
    private static final long TTL_MS = 7L * 24 * 3600 * 1000;
    private static final int CONCORRENCIA = 8;
    public static final List<String> RAIZES = List.of("MLB5672", "MLB271599", "MLB1403", "MLB1071", "MLB1367", "MLB1368", "MLB1384", "MLB1246", "MLB1132", "MLB1430", "MLB1039", "MLB1743", "MLB1574", "MLB1051", "MLB1500", "MLB5726", "MLB1000", "MLB1276", "MLB263532", "MLB12404", "MLB1144", "MLB1499", "MLB1648", "MLB1182", "MLB3937", "MLB1196", "MLB1168", "MLB264586", "MLB1953");
    private static final Map<String, List<String>> SINONIMOS = Map.ofEntries(
            Map.entry("infantil", List.of("crianca", "bebe", "kids", "menino", "menina", "brinquedo")),
            Map.entry("crianca", List.of("infantil", "kids", "menino", "menina")),
            Map.entry("carro", List.of("automotivo", "veiculo", "carros")),
            Map.entry("veiculo", List.of("automotivo", "carro", "moto")),
            Map.entry("automotivo", List.of("carro", "veiculo")),
            Map.entry("moto", List.of("motocicleta", "motociclista")),
            Map.entry("celular", List.of("smartphone", "telefone")),
            Map.entry("computador", List.of("informatica", "notebook", "pc")),
            Map.entry("cozinha", List.of("culinaria", "panela", "utensilio")),
            Map.entry("casa", List.of("decoracao", "moveis", "lar")),
            Map.entry("academia", List.of("fitness", "musculacao", "treino")),
            Map.entry("fitness", List.of("academia", "musculacao", "esporte")),
            Map.entry("pet", List.of("cachorro", "gato", "animal", "caes")),
            Map.entry("cachorro", List.of("cao", "caes", "pet")),
            Map.entry("beleza", List.of("maquiagem", "cabelo", "cuidado", "perfume")),
            Map.entry("roupa", List.of("vestuario", "moda", "camiseta", "calca")),
            Map.entry("moda", List.of("roupa", "vestuario", "calcado", "bolsa")),
            Map.entry("ferramenta", List.of("furadeira", "parafusadeira", "oficina")),
            Map.entry("game", List.of("videogame", "console", "jogo")),
            Map.entry("jogo", List.of("game", "videogame", "tabuleiro")),
            Map.entry("pesca", List.of("pescaria", "vara", "molinete", "isca")),
            Map.entry("camping", List.of("acampamento", "barraca", "trilha")),
            Map.entry("churrasco", List.of("churrasqueira", "grelha", "espeto")),
            Map.entry("jardim", List.of("jardinagem", "planta", "horta")),
            Map.entry("escritorio", List.of("papelaria", "escolar", "caderno")),
            Map.entry("festa", List.of("aniversario", "lembrancinha")),
            Map.entry("saude", List.of("suplemento", "vitamina", "ortopedico", "massagem")));

    public static class No {
        public String id, name, parentId;
        public Integer total;
        public List<String> children; // null = ainda não buscada
    }

    private final Map<String, No> nos = new ConcurrentHashMap<>();
    private volatile long montadaEm = 0;
    private volatile boolean carregada = false;
    private volatile Future<?> montando = null;
    private final ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor();
    private final Path arquivo = DotEnv.raiz().resolve("../apps/api/.cache/ml-categories.json").normalize();

    private synchronized void carregaDoDisco() {
        if (carregada) return;
        carregada = true;
        try {
            if (!Files.isRegularFile(arquivo)) return;
            Map<String, Object> c = Texto.mapa(Http.JSON.readValue(Files.readString(arquivo, StandardCharsets.UTF_8), Object.class));
            Double b = Texto.numero(c.get("builtAt"));
            montadaEm = b == null ? 0 : b.longValue();
            for (Object o : Texto.mapa(c.get("nodes")).values()) {
                Map<String, Object> m = Texto.mapa(o);
                No n = new No();
                n.id = String.valueOf(m.get("id")); n.name = String.valueOf(m.get("name")); n.parentId = Texto.str(m.get("parentId"));
                Double t = Texto.numero(m.get("total")); n.total = t == null ? null : t.intValue();
                n.children = m.get("children") == null ? null : Texto.listaTexto(m.get("children"));
                nos.put(n.id, n);
            }
        } catch (Exception e) { /* sem cache ainda */ }
    }

    private void salvaNoDisco() {
        try {
            Files.createDirectories(arquivo.getParent());
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("builtAt", montadaEm);
            Map<String, Object> ns = new LinkedHashMap<>();
            for (No n : nos.values()) {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("id", n.id); m.put("name", n.name);
                if (n.total != null) m.put("total", n.total);
                if (n.parentId != null) m.put("parentId", n.parentId);
                if (n.children != null) m.put("children", n.children);
                ns.put(n.id, m);
            }
            out.put("nodes", ns);
            Files.writeString(arquivo, Http.JSON.writeValueAsString(out), StandardCharsets.UTF_8);
        } catch (Exception e) { log.warn("Categorias ML: não consegui gravar o cache: {}", e.getMessage()); }
    }

    private No busca(String id) {
        Http.Resposta r = Http.get(API + "/categories/" + Http.url(id), Map.of("accept", "application/json"));
        if (r.status() != 200) return null;
        Map<String, Object> d = r.mapa();
        if (d.get("id") == null) return null;
        List<Object> caminho = Texto.lista(d.get("path_from_root"));
        No n = new No();
        n.id = String.valueOf(d.get("id"));
        n.name = d.get("name") == null ? n.id : String.valueOf(d.get("name"));
        Double t = Texto.positivo(d.get("total_items_in_this_category")); n.total = t == null ? null : t.intValue();
        n.parentId = caminho.size() >= 2 ? String.valueOf(Texto.mapa(caminho.get(caminho.size() - 2)).get("id")) : null;
        List<String> filhos = new ArrayList<>();
        for (Object ko : Texto.lista(d.get("children_categories"))) {
            Map<String, Object> k = Texto.mapa(ko);
            String kid = String.valueOf(k.get("id"));
            filhos.add(kid);
            No f = nos.get(kid);
            Double kt = Texto.positivo(k.get("total_items_in_this_category"));
            if (f != null) { f.name = k.get("name") == null ? f.name : String.valueOf(k.get("name")); if (kt != null) f.total = kt.intValue(); f.parentId = n.id; }
            else { f = new No(); f.id = kid; f.name = k.get("name") == null ? kid : String.valueOf(k.get("name")); f.total = kt == null ? null : kt.intValue(); f.parentId = n.id; nos.put(kid, f); }
        }
        n.children = filhos;
        nos.put(n.id, n);
        return n;
    }

    private void emParalelo(List<String> ids, java.util.function.Consumer<String> fn) {
        Semaphore s = new Semaphore(CONCORRENCIA);
        List<Future<?>> fs = new ArrayList<>();
        for (String id : ids) fs.add(pool.submit(() -> { s.acquire(); try { fn.accept(id); } catch (RuntimeException ignorado) { } finally { s.release(); } return null; }));
        for (Future<?> f : fs) { try { f.get(); } catch (Exception ignorado) { } }
    }

    /** Monta raízes + primeiro nível (~450 categorias) em segundo plano. Idempotente. */
    public synchronized void aquece() {
        carregaDoDisco();
        if (montando != null && !montando.isDone()) return;
        if (nos.size() > 100 && System.currentTimeMillis() - montadaEm < TTL_MS) return;
        montando = pool.submit(() -> {
            long t0 = System.currentTimeMillis();
            emParalelo(RAIZES, this::busca);
            List<String> nivel1 = new ArrayList<>();
            for (String r : RAIZES) { No n = nos.get(r); if (n != null && n.children != null) for (String c : n.children) { No f = nos.get(c); if (f == null || f.children == null) nivel1.add(c); } }
            emParalelo(nivel1, this::busca);
            montadaEm = System.currentTimeMillis();
            salvaNoDisco();
            log.info("Categorias ML: {} categorias carregadas em {}s.", nos.size(), (System.currentTimeMillis() - t0) / 1000);
        });
    }

    public boolean pronta() { carregaDoDisco(); return nos.size() > 100; }

    private static String radical(String w) { return w.length() >= 7 ? w.substring(0, w.length() - 2) : w.length() >= 5 ? w.substring(0, w.length() - 1) : w; }

    private List<String> caminho(String id) {
        LinkedList<String> out = new LinkedList<>();
        No cur = nos.get(id);
        int guard = 0;
        while (cur != null && guard++ < 10) { out.addFirst(cur.name); cur = cur.parentId != null ? nos.get(cur.parentId) : null; }
        return out;
    }

    private static boolean bate(String w, String st) {
        return w.startsWith(st) && (w.length() - st.length()) <= (st.length() >= 5 ? 3 : st.length() >= 4 ? 2 : 1);
    }

    /** Categorias cujo nome casa com o nicho digitado, cada uma com suas subcategorias. */
    public Map<String, Object> procura(String queryRaw, int maxGrupos) {
        carregaDoDisco();
        boolean ready = pronta();
        if (!ready) aquece();
        String query = queryRaw.trim();
        List<String> tokens = new ArrayList<>();
        for (String w : Texto.palavras(query)) if (w.length() >= 3 && !List.of("para", "com", "dos", "das").contains(w)) tokens.add(w);
        List<String> direto = tokens.stream().map(MlCategorias::radical).toList();
        List<String> porSinonimo = new ArrayList<>();
        for (String t : tokens) for (String s : SINONIMOS.getOrDefault(t, SINONIMOS.getOrDefault(radical(t), List.of()))) porSinonimo.add(radical(Texto.fold(s)));
        java.util.function.Function<String, Integer> score = name -> {
            List<String> ws = Texto.palavras(name);
            if (direto.stream().anyMatch(st -> ws.stream().anyMatch(w -> bate(w, st)))) return 2;
            if (porSinonimo.stream().anyMatch(st -> ws.stream().anyMatch(w -> bate(w, st)))) return 1;
            return 0;
        };
        java.util.function.Predicate<String> adulto = id -> caminho(id).stream().anyMatch(n -> Texto.fold(n).equals("adultos"));
        java.util.function.Supplier<Map<No, Integer>> acha = () -> {
            Map<No, Integer> m = new LinkedHashMap<>();
            for (No n : nos.values()) { int s = score.apply(n.name); if (s > 0 && !adulto.test(n.id)) m.put(n, s); }
            return m;
        };
        Map<No, Integer> hits = acha.get();
        List<String> expandir = hits.keySet().stream().filter(n -> n.children == null)
                .sorted((a, b) -> (b.total == null ? 0 : b.total) - (a.total == null ? 0 : a.total)).limit(60).map(n -> n.id).toList();
        emParalelo(expandir, id -> { No n = nos.get(id); if (n == null || n.children == null) busca(id); });
        hits = acha.get();
        Set<String> ids = hits.keySet().stream().map(n -> n.id).collect(java.util.stream.Collectors.toSet());
        Map<No, Integer> fh = hits;
        List<Map<String, Object>> groups = hits.keySet().stream()
                .filter(m -> !(m.parentId != null && ids.contains(m.parentId) && (m.children == null || m.children.isEmpty())))
                .sorted((a, b) -> { int d = fh.get(b) - fh.get(a); return d != 0 ? d : (b.total == null ? 0 : b.total) - (a.total == null ? 0 : a.total); })
                .limit(maxGrupos)
                .map(m -> {
                    Map<String, Object> g = new LinkedHashMap<>();
                    g.put("id", m.id); g.put("name", m.name); g.put("total", m.total);
                    List<String> p = caminho(m.id); g.put("path", p.isEmpty() ? p : p.subList(0, p.size() - 1));
                    List<Map<String, Object>> ch = new ArrayList<>();
                    for (String cid : m.children == null ? List.<String>of() : m.children) {
                        No c = nos.get(cid);
                        if (c == null) continue;
                        Map<String, Object> cm = new LinkedHashMap<>(); cm.put("id", c.id); cm.put("name", c.name); cm.put("total", c.total); ch.add(cm);
                    }
                    ch.sort((a, b) -> (Texto.numero(b.get("total")) == null ? 0 : Texto.numero(b.get("total")).intValue()) - (Texto.numero(a.get("total")) == null ? 0 : Texto.numero(a.get("total")).intValue()));
                    g.put("children", ch);
                    return g;
                }).toList();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("query", query); out.put("ready", ready); out.put("groups", groups); out.put("totalMatches", hits.size());
        return out;
    }
}
