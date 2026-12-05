package dev.minephone;

import javax.imageio.ImageIO;
import javax.sound.sampled.*;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.io.*;
import java.nio.file.*;
import java.util.function.BooleanSupplier;

/** Runs without Minecraft. args: work-dir [ws://localhost:PORT] */
public class CoreTest {
    static int passed, failed;
    static void check(String name, boolean ok) {
        System.out.println((ok ? "PASS " : "FAIL ") + name);
        if (ok) passed++; else failed++;
    }
    static PhoneCore phone(Path dir, String name) {
        return new PhoneCore(dir, new PhoneCore.Host() {
            public String playerName() { return name; }
            public String clipboard() { return ""; }
            public void openUrl(String url) {}
            public void closePhone() {}
        });
    }
    static BufferedImage frame(PhoneCore p) {
        BufferedImage img = new BufferedImage(PhoneCore.W, PhoneCore.H, BufferedImage.TYPE_INT_ARGB);
        Graphics2D g = img.createGraphics();
        p.render(g);
        g.dispose();
        return img;
    }
    static void settle(PhoneCore p) throws Exception { for (int i = 0; i < 12; i++) { p.tick(); frame(p); Thread.sleep(30); } }
    static void shot(PhoneCore p, Path out, String name) throws Exception { settle(p); ImageIO.write(frame(p), "png", out.resolve(name + ".png").toFile()); }
    static boolean await(BooleanSupplier c, PhoneCore... phones) throws Exception {
        for (int i = 0; i < 250; i++) {
            for (PhoneCore p : phones) p.tick();
            if (c.getAsBoolean()) return true;
            Thread.sleep(20);
        }
        return false;
    }
    static void unlock(PhoneCore p) { p.onOpen(); frame(p); p.mouseDown(220, 600); p.mouseUp(220, 300); }

    public static void main(String[] args) throws Exception {
        Path work = Path.of(args[0]), shots = Files.createDirectories(work.resolve("shots"));
        // chess: standard perft node counts
        PhoneCore.Chess c = new PhoneCore.Chess();
        check("perft(1..4) from start", c.perft(1) == 20 && c.perft(2) == 400 && c.perft(3) == 8902 && c.perft(4) == 197281);
        PhoneCore.Chess k = fen(c, "r3k2r/p1ppqpb1/bn2pnp1/3PN3/1p2P3/2N2Q1p/PPPBBPPP/R3K2R");
        check("perft Kiwipete (castling, en passant, promotion)", k.perft(1) == 48 && k.perft(2) == 2039 && k.perft(3) == 97862);
        PhoneCore.Chess mate = new PhoneCore.Chess();
        for (String mv : new String[]{"f2f3", "e7e5", "g2g4", "d8h4"}) mate.play(find(mate, mv));
        check("fool's mate detected", "Checkmate - Black wins".equals(mate.result()));
        PhoneCore.Chess ai = new PhoneCore.Chess();
        check("AI returns a legal move", ai.moves().contains(ai.bestMove(3)));

        PhoneCore.Blocks b = new PhoneCore.Blocks(1);
        for (int x = 0; x < 7; x++) b.grid[x] = 1;
        b.tray[0] = 0;
        check("blocks: full row clears and scores", b.place(0, 7, 0) && b.grid[0] == 0 && b.score == 11);
        check("blocks: cannot place out of bounds", !b.place(1, 8, 8));
        for (int i = 0; i < 64; i++) b.grid[i] = 1;
        check("blocks: game over on full board", b.over());

        PhoneCore.Runner r = new PhoneCore.Runner(1);
        r.items.add(new PhoneCore.Runner.Item(1, 1, 1)); r.jump(); r.step(0.1);
        check("runner: jump clears low barrier", !r.dead);
        r.items.add(new PhoneCore.Runner.Item(1, 3, 1)); r.step(0.1);
        check("runner: train collision ends run", r.dead);

        boolean mu = true;
        for (int s = -30000; s <= 30000; s += 500) mu &= Math.abs(PhoneCore.fromMuLaw(PhoneCore.toMuLaw(s)) - s) <= Math.max(16, Math.abs(s) / 16);
        check("mu-law round trip", mu);
        check("M3U keeps only playable https audio", PhoneCore.parseM3u("#EXTM3U\n#EXTINF:3,A - B\nhttps://x.test/b.wav\nhttps://x.test/c.mp3\nfile:///etc/passwd").size() == 1);
        check("playlist link detection", "PLabc".equals(PhoneCore.youtubePlaylistId("https://www.youtube.com/playlist?list=PLabc"))
                && PhoneCore.youtubePlaylistId("https://open.spotify.com/playlist/1") == null);
        check("server URL policy", PhoneCore.allowedServer("wss://a.example") && PhoneCore.allowedServer("ws://localhost:1")
                && !PhoneCore.allowedServer("ws://a.example") && !PhoneCore.allowedServer("http://localhost"));

        // UI: every app opens and renders; saved data survives a restart
        Path dir = work.resolve("ui");
        PhoneCore p = phone(dir, "Steve");
        p.onOpen();
        shot(p, shots, "lock");
        unlock(p);
        shot(p, shots, "home");
        for (String id : new String[]{"messages", "calls", "contacts", "music", "youtube", "tiktok", "chess", "runner", "blocks", "ai", "notes", "store", "settings"}) {
            if (id.equals("notes")) p.store.obj("installed").addProperty("notes", 1);
            p.launch(id);
            shot(p, shots, id);
        }
        p.launch("settings");
        settle(p);
        p.mouseDown(178, 208); p.mouseUp(178, 208);   // where the App Store icon sits on the home screen
        check("home icons are not clickable under an open app", p.app.id.equals("settings"));
        p.launch("chess");
        settle(p);
        p.mouseDown(220, 187); p.mouseUp(220, 187);
        shot(p, shots, "chess_game");
        // click e2 then e4; the computer should answer
        click(p, 30, 150, 4, 6); click(p, 30, 150, 4, 4);
        for (int i = 0; i < 400; i++) { p.tick(); frame(p); Thread.sleep(20); }
        shot(p, shots, "chess_moved");
        // a short WAV plays through to the library list
        try (AudioInputStream in = new AudioInputStream(new ByteArrayInputStream(new byte[16000]), new AudioFormat(8000, 16, 1, true, false), 8000)) {
            AudioSystem.write(in, AudioFileFormat.Type.WAVE, dir.resolve("music/Test Artist - Test Song.wav").toFile());
        }
        check("music library reads artist and title", p.music.library().size() == 1 && p.music.library().get(0).artist.equals("Test Artist"));
        p.store.put("wallpaper", "g2");
        p.store.score("runner", 123);
        p.shutdown();
        PhoneCore p2 = phone(dir, "Steve");
        check("settings and high score persist", p2.store.str("wallpaper").equals("g2") && p2.store.score("runner", 0) == 123);
        p2.store.uninstall("chess");
        check("uninstall removes app and folder entry", !p2.store.installed("chess") && !p2.store.pages().toString().contains("chess"));
        p2.shutdown();

        if (args.length > 1) online(work, shots, args[1]);
        System.out.println(passed + " passed, " + failed + " failed");
        System.exit(failed == 0 ? 0 : 1);
    }

    static void online(Path work, Path shots, String url) throws Exception {
        PhoneCore a = phone(work.resolve("alice"), "Alice"), b = phone(work.resolve("bob"), "Bob_1");
        for (PhoneCore p : new PhoneCore[]{a, b}) { p.store.put("server", url); p.net.connect(); }
        check("both phones connect", await(() -> a.net.online && b.net.online, a, b));
        a.store.arr("contacts").add("Bob_1"); a.net.send("contact_add", "user", "Bob_1");
        a.net.send("msg", "to", "Bob_1", "text", "too early");
        await(() -> false, a, b);
        check("stranger cannot message you", b.store.arr("messages").size() == 0);
        b.store.arr("contacts").add("Alice"); b.net.send("contact_add", "user", "Alice");
        check("mutual contacts see each other online", await(() -> a.net.presence.contains("Bob_1") && b.net.presence.contains("Alice"), a, b));
        a.net.send("msg", "to", "Bob_1", "text", "hi from another server");
        check("direct message delivered", await(() -> b.store.arr("messages").size() == 1, a, b));
        var group = a.json("type", "group_create", "name", "Squad");
        var members = new com.google.gson.JsonArray(); members.add("Bob_1"); group.add("members", members);
        a.net.send(group);
        check("group created for both", await(() -> b.store.arr("groups").size() == 1 && a.store.arr("groups").size() == 1, a, b));
        a.net.send("msg", "to", b.store.arr("groups").get(0).getAsJsonObject().get("id").getAsString(), "text", "group hello");
        check("group message delivered", await(() -> b.store.arr("messages").size() == 2, a, b));
        a.startCall("Bob_1");
        check("incoming call rings", await(() -> "incoming".equals(b.callState), a, b));
        unlock(b); b.launch("calls"); shot(b, shots, "incoming_call");
        b.answerCall();
        check("call becomes active on both", await(() -> "active".equals(a.callState) && "active".equals(b.callState), a, b));
        a.endCall(true);
        check("hang up reaches the other side", await(() -> b.callState == null, a, b));
        unlock(a); a.launch("ai"); settle(a);
        a.mouseDown(150, 676); a.mouseUp(150, 676);
        a.typed("hi");
        a.key(257);
        check("AI answer streams into the chat (mock AI service)", await(() -> a.store.arr("aiChats").toString().contains("Hello from mock"), a));
        shot(a, shots, "ai_answer");
        unlock(b); b.launch("messages"); shot(b, shots, "messages_list");
        b.shutdown();
        check("presence goes offline", await(() -> !a.net.presence.contains("Bob_1"), a));
        PhoneCore thief = phone(work.resolve("thief"), "Alice");
        thief.store.put("server", url); thief.net.connect();
        check("a taken username is rejected", await(() -> thief.net.state.contains("someone else"), thief) && !thief.net.online);
        thief.shutdown();
        a.shutdown();
    }

    static void click(PhoneCore p, int ox, int oy, int file, int row) throws Exception {
        frame(p);
        int x = 50 + (340 - 320) / 2 + file * 40 + 20, y = 20 + 130 + row * 40 + 20;
        p.mouseDown(x, y); p.mouseUp(x, y);
        frame(p);
    }
    static int find(PhoneCore.Chess c, String uci) {
        for (int m : c.moves()) if ((PhoneCore.Chess.square(m & 63) + PhoneCore.Chess.square(m >> 6 & 63)).equals(uci)) return m;
        throw new AssertionError(uci);
    }
    static PhoneCore.Chess fen(PhoneCore.Chess base, String placement) {
        PhoneCore.Chess c = new PhoneCore.Chess(base);
        java.util.Arrays.fill(c.b, 0);
        int i = 0;
        for (char ch : placement.toCharArray()) {
            if (ch == '/') continue;
            if (Character.isDigit(ch)) { i += ch - '0'; continue; }
            int t = "pnbrqk".indexOf(Character.toLowerCase(ch)) + 1;
            c.b[i++] = Character.isUpperCase(ch) ? t : -t;
        }
        return c;
    }
}
