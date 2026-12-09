package br.ofertasdahora.ofertas;

import br.ofertasdahora.util.Texto;

import java.time.Instant;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Agenda das automações e dos listões: intervalo em minutos e janela do dia (início–fim) no fuso. */
public final class Agenda {
    public static final String TZ = "America/Sao_Paulo";
    private Agenda() {}

    /** Minutos desde a meia-noite no fuso informado (fuso inválido cai em São Paulo). */
    public static int minutosDoDia(Instant agora, String fuso) {
        ZoneId z;
        try { z = ZoneId.of(fuso == null || fuso.isBlank() ? TZ : fuso); } catch (Exception e) { z = ZoneId.of(TZ); }
        ZonedDateTime d = agora.atZone(z);
        return d.getHour() * 60 + d.getMinute();
    }

    private static Integer paraMin(String hhmm) {
        Matcher m = Pattern.compile("^(\\d{1,2}):(\\d{2})$").matcher(hhmm == null ? "" : hhmm);
        return m.find() ? Integer.parseInt(m.group(1)) * 60 + Integer.parseInt(m.group(2)) : null;
    }

    /** Janela do dia; aceita virar a meia-noite (ex.: 20:00 → 02:00). */
    public static boolean naJanela(int nowMin, String start, String end) {
        Integer s = paraMin(start), e = paraMin(end);
        if (s == null && e == null) return true;
        if (s != null && e == null) return nowMin >= s;
        if (s == null) return nowMin <= e;
        return s <= e ? nowMin >= s && nowMin <= e : nowMin >= s || nowMin <= e;
    }

    /**
     * Há quantos minutos a janela abriu (aceita virar a meia-noite), ou null se agora está fora dela.
     * Sem início definido a janela está sempre aberta: devolve um dia inteiro.
     */
    public static Integer minutosDesdeAbertura(int nowMin, String start, String end) {
        if (!naJanela(nowMin, start, end)) return null;
        Integer s = paraMin(start);
        if (s == null) return 24 * 60;
        return nowMin >= s ? nowMin - s : nowMin + 24 * 60 - s;
    }

    /** "a cada 2h das 08:00 às 22:00", ou null se não está agendada. */
    public static String descreve(Map<String, Object> schedule) {
        Double ev = Texto.positivo(schedule == null ? null : schedule.get("everyMinutes"));
        if (ev == null) return null;
        int every = ev.intValue();
        String txt = every >= 60 && every % 60 == 0 ? (every / 60) + "h" : every + " min";
        String st = Texto.str(schedule.get("startTime")), en = Texto.str(schedule.get("endTime"));
        String win = (st != null && !st.isBlank()) || (en != null && !en.isBlank()) ? " das " + (st == null || st.isBlank() ? "00:00" : st) + " às " + (en == null || en.isBlank() ? "23:59" : en) : "";
        return "a cada " + txt + win;
    }
}
