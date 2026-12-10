package br.ofertasdahora;

import java.awt.*;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.file.*;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Ponto de entrada do programa (pedido do usuário em 2026-11-05: "um exe, sem um monte de janelas, gastando menos memória").
 *
 *  - Sem argumento: é o VIGIA, aberto pelo achadinho\OfertasDaHora.exe. Não tem janela: fica só como ícone perto do
 *    relógio, liga o PostgreSQL escondido, sobe o sistema num processo javaw separado e o RELIGA sozinho se ele cair
 *    (a parte nativa da biblioteca de WhatsApp já derrubou o Java uma vez). Menu do ícone: Abrir painel, Reiniciar, Parar.
 *    Só existe um vigia por vez (trava em dados\vigia.lock); abrir o exe de novo só abre o painel.
 *  - "--sistema": é o sistema de verdade (Spring Boot), com as opções de pouca memória de {@link #OPCOES_SISTEMA}.
 */
public final class Lancador {
    private static final String PAINEL = "http://127.0.0.1:3333";
    private static final long LOG_MAX = 5L * 1024 * 1024;

    /**
     * Opções do Java do sistema, pensadas para gastar pouca memória (antes: -Xmx768m e o coletor padrão, ~420 MB).
     * SerialGC: um só usuário e poucas tarefas, não precisa do G1 (que reserva bem mais memória).
     * TieredStopAtLevel=1: compila só o nível rápido (menos memória de código e menos linhas de compilação).
     * ExitOnOutOfMemoryError: se faltar memória, sai e o vigia religa, em vez de ficar travado pela metade.
     * Medido em 2026-11-05: só ~31 MB de dados vivos; com teto de 448 MB o coletor deixava o lixo chegar a 445 MB.
     * O SerialGC só limpa de verdade quando enche, então o teto vira o consumo: 224 MB (7x os dados vivos) e
     * Min/MaxHeapFreeRatio fazem o Java devolver ao Windows a memória que sobra depois de limpar.
     */
    static final List<String> OPCOES_SISTEMA = List.of(
            "-Xms48m", "-Xmx224m", "-Xss512k",
            "-XX:+UseSerialGC", "-XX:MinHeapFreeRatio=10", "-XX:MaxHeapFreeRatio=30",
            "-XX:+UseCompactObjectHeaders", "-XX:TieredStopAtLevel=1",
            "-XX:MaxMetaspaceSize=256m", "-XX:ReservedCodeCacheSize=64m",
            "-XX:+ExitOnOutOfMemoryError",
            "--enable-native-access=ALL-UNNAMED");

    private static Path raiz;           // pasta achadinho
    private static Path logs;
    private static volatile Process filho;
    private static volatile boolean parando = false;
    private static volatile boolean reiniciando = false;
    private static TrayIcon icone;

    public static void main(String[] args) throws Exception {
        if (args.length > 0 && "--sistema".equals(args[0])) {
            AchadinhoApplication.main(Arrays.copyOfRange(args, 1, args.length));
            return;
        }
        raiz = Path.of(System.getProperty("achadinho.raiz", "")).toAbsolutePath().normalize();
        logs = raiz.resolve("../logs").normalize();
        Files.createDirectories(logs);
        Files.createDirectories(raiz.resolve("dados"));
        Path log = logs.resolve("java.log");

        // Um vigia só: se já tem um rodando, só abre o painel.
        FileChannel canal = FileChannel.open(raiz.resolve("dados/vigia.lock"), StandardOpenOption.CREATE, StandardOpenOption.WRITE);
        FileLock trava = canal.tryLock();
        if (trava == null) { abrePainel(); System.exit(0); }

        // Iniciado pelo menu (.bat) ou pelo exe: sem sistema "solto" rodando do jeito antigo (dois na mesma porta).
        if (portaOcupada()) { abrePainel(); System.exit(0); }

        criaIcone();
        aviso("Ligando o Robô de Ofertas 2.0...");
        ligaPostgres();
        Files.deleteIfExists(raiz.resolve("dados/PARADO"));
        boolean primeira = true;
        while (!parando) {
            giraLog(log);
            linhaLog(log, "===== " + agora() + " sistema iniciado (vigia do OfertasDaHora.exe)");
            filho = sobe(log);
            if (primeira) { primeira = false; esperaEAbre(); }
            int saida = filho.waitFor();
            if (parando || Files.exists(raiz.resolve("dados/PARADO"))) break;
            if (reiniciando) { reiniciando = false; linhaLog(log, "===== " + agora() + " reiniciado pelo ícone"); continue; }
            linhaLog(log, "===== " + agora() + " o sistema caiu (codigo " + saida + "); religando em 10 s");
            aviso("O sistema parou e está sendo religado...");
            Thread.sleep(10_000);
        }
        Files.deleteIfExists(raiz.resolve("dados/PARADO"));
        trava.release();
        canal.close();
        if (icone != null) SystemTray.getSystemTray().remove(icone);
        System.exit(0);
    }

    /** javaw (sem janela) com as opções de pouca memória, o mesmo jar e "--sistema"; a saída vai para logs\java.log. */
    private static Process sobe(Path log) throws IOException {
        Path javaw = Path.of(System.getProperty("java.home"), "bin", "javaw.exe");
        if (!Files.exists(javaw)) javaw = Path.of(System.getProperty("java.home"), "bin", "java");
        Path jar;
        try { jar = Path.of(Lancador.class.getProtectionDomain().getCodeSource().getLocation().toURI()); }
        catch (Exception e) { jar = raiz.resolve("alvo/achadinho.jar"); }
        if (!jar.toString().endsWith(".jar")) jar = raiz.resolve("alvo/achadinho.jar"); // rodando de dentro do jar do Spring
        List<String> cmd = new ArrayList<>();
        cmd.add(javaw.toString());
        cmd.addAll(OPCOES_SISTEMA);
        cmd.add("-XX:ErrorFile=" + logs.resolve("java-queda-%p.log"));
        cmd.add("-Dachadinho.raiz=" + raiz);
        cmd.add("-jar");
        cmd.add(jar.toString());
        cmd.add("--sistema");
        return new ProcessBuilder(cmd).directory(raiz.toFile()).redirectErrorStream(true)
                .redirectOutput(ProcessBuilder.Redirect.appendTo(log.toFile())).start();
    }

    /**
     * Liga o PostgreSQL pelo tools\postgres.bat. O Java cria o processo sem janela (CREATE_NO_WINDOW) e o
     * postgres.bat já sobe o servidor num console oculto próprio.
     */
    private static void ligaPostgres() {
        try {
            Path bat = raiz.resolve("../tools/postgres.bat").normalize();
            Process p = new ProcessBuilder("cmd.exe", "/c", bat.toString(), "start").directory(bat.getParent().toFile())
                    .redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.appendTo(logs.resolve("postgres-inicio.log").toFile()))
                    .start();
            if (p.waitFor() != 0) aviso("Não consegui ligar o banco de dados. Veja logs\\postgres.log");
        } catch (Exception e) { aviso("Não consegui ligar o banco de dados: " + e.getMessage()); }
    }

    private static boolean portaOcupada() {
        try (Socket s = new Socket()) { s.connect(new InetSocketAddress("127.0.0.1", 3333), 500); return true; }
        catch (IOException e) { return false; }
    }

    private static void esperaEAbre() {
        Thread.startVirtualThread(() -> {
            for (int i = 0; i < 180 && !parando; i++) {
                if (portaOcupada()) { aviso("Robô de Ofertas 2.0 ligado. Clique duas vezes no ícone para abrir o painel."); abrePainel(); return; }
                try { Thread.sleep(1000); } catch (InterruptedException x) { return; }
            }
        });
    }

    private static void abrePainel() {
        try {
            if (Desktop.isDesktopSupported() && Desktop.getDesktop().isSupported(Desktop.Action.BROWSE)) Desktop.getDesktop().browse(URI.create(PAINEL));
            else new ProcessBuilder("rundll32", "url.dll,FileProtocolHandler", PAINEL).start();
        } catch (Exception ignorado) { }
    }

    /** java.log acima de 5 MB vira java.log.1 (o anterior é descartado). Só com o sistema parado (o arquivo fica livre). */
    private static void giraLog(Path log) {
        try {
            if (Files.exists(log) && Files.size(log) > LOG_MAX) Files.move(log, log.resolveSibling("java.log.1"), StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException ignorado) { }
    }

    private static void linhaLog(Path log, String t) {
        try { Files.writeString(log, t + System.lineSeparator(), StandardOpenOption.CREATE, StandardOpenOption.APPEND); } catch (IOException ignorado) { }
    }

    private static String agora() { return LocalDateTime.now().format(DateTimeFormatter.ofPattern("dd/MM/yyyy HH:mm:ss")); }

    private static void mataFilho() {
        Process p = filho;
        if (p != null) { p.descendants().forEach(ProcessHandle::destroyForcibly); p.destroyForcibly(); }
    }

    // ---------- ícone perto do relógio ----------

    private static void criaIcone() {
        if (GraphicsEnvironment.isHeadless() || !SystemTray.isSupported()) return;
        PopupMenu menu = new PopupMenu();
        MenuItem abrir = new MenuItem("Abrir painel");
        abrir.addActionListener(e -> abrePainel());
        MenuItem reiniciar = new MenuItem("Reiniciar o sistema");
        reiniciar.addActionListener(e -> { reiniciando = true; aviso("Reiniciando..."); mataFilho(); });
        MenuItem parar = new MenuItem("Parar o sistema");
        parar.addActionListener(e -> { parando = true; mataFilho(); });
        menu.add(abrir);
        menu.add(reiniciar);
        menu.addSeparator();
        menu.add(parar);
        icone = new TrayIcon(desenhaIcone(), "Robô de Ofertas 2.0", menu);
        icone.setImageAutoSize(true);
        icone.addActionListener(e -> abrePainel()); // clique duplo abre o painel
        try { SystemTray.getSystemTray().add(icone); } catch (AWTException e) { icone = null; }
    }

    private static void aviso(String t) {
        if (icone != null) icone.displayMessage("Robô de Ofertas 2.0", t, TrayIcon.MessageType.NONE);
    }

    /** Quadrado laranja com um raio branco (o mesmo desenho do OfertasDaHora.exe). */
    static BufferedImage desenhaIcone() {
        BufferedImage img = new BufferedImage(64, 64, BufferedImage.TYPE_INT_ARGB);
        Graphics2D g = img.createGraphics();
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        g.setColor(new Color(0xFF6A1A));
        g.fillRoundRect(0, 0, 64, 64, 16, 16);
        g.setColor(Color.WHITE);
        g.fillPolygon(new int[]{36, 18, 30, 26, 46, 34}, new int[]{8, 36, 36, 56, 26, 26}, 6);
        g.dispose();
        return img;
    }

    private Lancador() {}
}
