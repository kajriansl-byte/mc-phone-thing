package dev.minephone;

import com.google.gson.*;
import javax.imageio.ImageIO;
import javax.sound.sampled.*;
import java.awt.*;
import java.awt.geom.*;
import java.awt.image.BufferedImage;
import java.io.*;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.*;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.List;
import java.util.concurrent.*;
import java.util.function.*;

/** The whole phone: UI, apps, networking and audio. No Minecraft imports, so it can be tested on a plain JDK. */
public final class PhoneCore {
    /** Everything the phone needs from the game. */
    public interface Host {
        String playerName();
        String clipboard();
        void openUrl(String url);
        void closePhone();
        /** Decode an OGG Vorbis file to a PCM stream, or null if unsupported. */
        default AudioInputStream decodeOgg(Path file) { return null; }
    }

    public static final int W = 440, H = 760;               // canvas, including the hand
    static final int SX = 50, SY = 20, SW = 340, SH = 700;  // phone screen inside the canvas
    static final int KEY_BACKSPACE = 259, KEY_ENTER = 257, KEY_LEFT = 263, KEY_RIGHT = 262,
            KEY_DOWN = 264, KEY_UP = 265, KEY_SPACE = 32;

    final Host host;
    final Path dir;
    final Store store;
    final Net net;
    final Music music;
    final Voice voice;
    private final ConcurrentLinkedQueue<Runnable> tasks = new ConcurrentLinkedQueue<>();
    private final ExecutorService worker = Executors.newFixedThreadPool(3, r -> daemon(r, "minephone-worker"));
    private final List<Hit> hits = new ArrayList<>();
    private final Map<String, BufferedImage> images = new HashMap<>();
    private final List<Note> notes = new ArrayList<>();
    private final Map<String, App> apps = new LinkedHashMap<>();

    App app;                         // open app, null = home screen
    private boolean locked = true, shade;
    private float openAnim, slide;   // app zoom and phone slide-in
    private boolean closingApp;
    private Point iconOrigin = new Point(SW / 2, SH / 2);
    private Field focus;
    private long last = System.nanoTime(), bannerUntil;
    private Hit pressed;
    private int downX, downY, dragX, dragY;
    private boolean dragging;
    private long downAt;
    // home screen
    private int page;
    private boolean arranging;
    private String held;             // item being moved
    private String openFolder;
    // calls
    String callPeer, callState;      // state: calling, incoming, active
    long callStart;

    public PhoneCore(Path dir, Host host) {
        this.host = host;
        this.dir = dir;
        try {
            Files.createDirectories(dir.resolve("music"));
            Files.createDirectories(dir.resolve("wallpapers"));
        } catch (IOException e) { throw new UncheckedIOException(e); }
        store = new Store(dir.resolve("state.json"));
        net = new Net();
        music = new Music();
        voice = new Voice();
        for (App a : List.of(new MessagesApp(), new CallsApp(), new ContactsApp(), new MusicApp(), new YouTubeApp(),
                new TikTokApp(), new ChessApp(), new RunnerGame(), new BlockGame(), new AIApp(), new NotesApp(),
                new StoreApp(), new SettingsApp())) apps.put(a.id, a);
        store.initDefaults(apps.values(), host.playerName());
        if (!store.str("server").isEmpty()) net.connect();
    }

    // ------------------------------------------------------------------ public input API (render thread only)

    /** Call every client tick, whether or not the phone is open. */
    public void tick() {
        Runnable r;
        while ((r = tasks.poll()) != null) {
            try { r.run(); } catch (RuntimeException e) { notify("MinePhone", "Error: " + e.getMessage(), null); }
        }
        ((ChessApp) apps.get("chess")).onlineTick();
        store.flush(false);
    }

    public void onOpen() { slide = 0; locked = true; shade = false; last = System.nanoTime(); if ("incoming".equals(callState)) { locked = false; launch("calls"); } }
    public void onClose() { focus = null; pressed = null; dragging = false; arranging = false; held = null;
        RunnerGame game = (RunnerGame) apps.get("runner");
        game.paused = game.run != null;
        store.flush(true);
    }
    public void shutdown() { endCall(true); music.stop(); net.close(); store.flush(true); worker.shutdownNow(); }
    public boolean typing() { return focus != null; }

    /** Text for the in-game HUD while the phone is closed, or null. */
    public String hudText() {
        if ("incoming".equals(callState)) return "Incoming call from " + callPeer + " - open your phone";
        if (!notes.isEmpty() && System.currentTimeMillis() < bannerUntil) return notes.get(0).title + ": " + clip(notes.get(0).body, 40);
        return null;
    }

    public void mouseDown(double x, double y) {
        downX = dragX = (int) x - SX;
        downY = dragY = (int) y - SY;
        downAt = System.currentTimeMillis();
        dragging = false;
        pressed = hitAt(downX, downY);
        if (app != null && !shade) app.down(downX, downY);
    }

    public void mouseDrag(double x, double y) {
        int nx = (int) x - SX, ny = (int) y - SY;
        if (!dragging && Math.hypot(nx - downX, ny - downY) > 8) dragging = true;
        if (dragging && app != null && !shade) { if (!app.drag(nx, ny)) app.scrollBy(dragY - ny); }
        dragX = nx;
        dragY = ny;
    }

    public void mouseUp(double x, double y) {
        mouseDrag(x, y);
        int ux = dragX, uy = dragY, dx = ux - downX, dy = uy - downY;
        if (locked) { if (dy < -80) locked = false; }
        else if (held != null) drop(ux, uy);
        else if (downY < 40 && dy > 80) shade = true;
        else if (shade && dy < -60) shade = false;
        else if (downY > SH - 30 && dy < -60) goHome();
        else if (app == null && openFolder == null && Math.abs(dx) > 60) page = clamp(page + (dx < 0 ? 1 : -1), 0, store.pages().size() - 1);
        if (app != null && !shade) app.up(ux, uy);
        Hit h = hitAt(ux, uy);
        if (!dragging && h != null && pressed != null && h.r.equals(pressed.r)) { focus = null; h.action.run(); }
        pressed = null;
        dragging = false;
    }

    public void scroll(double amount) {
        if (app != null) app.scrollBy((int) (-amount * 30));
        else if (!locked) page = clamp(page - (int) Math.signum(amount), 0, store.pages().size() - 1);
    }

    public void key(int code) {
        if (focus != null) {
            if (code == KEY_BACKSPACE && !focus.text.isEmpty()) focus.text = focus.text.substring(0, focus.text.length() - 1);
            if (code == KEY_ENTER && focus.submit != null) focus.submit.run();
        } else if (app != null) app.key(code);
        else if (locked && (code == KEY_ENTER || code == KEY_SPACE)) locked = false;
    }

    public void typed(String s) {
        if (focus == null) return;
        s = s.replaceAll("\\p{Cntrl}", " ");
        focus.text = clip(focus.text + s, focus.max);
    }

    public void paste() { String c = host.clipboard(); if (c != null) typed(c); }

    /** Draw the current frame. The caller supplies a W x H coordinate space. */
    public void render(Graphics2D g) {
        long now = System.nanoTime();
        float dt = Math.min(0.05f, (now - last) / 1e9f);
        last = now;
        hits.clear();
        slide = Math.min(1, slide + dt * 5);
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
        g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
        g.translate(0, Math.round((1 - ease(slide)) * H));
        // blocky Minecraft-style arm holding the phone
        fill(g, 0x8F6A50, 300, 700, 130, 60, 0);
        fill(g, 0x2B8C8C, 310, 730, 130, 30, 0);
        fill(g, 0x15151A, SX - 10, SY - 10, SW + 20, SH + 20, 56);
        Graphics2D s = (Graphics2D) g.create();
        s.translate(SX, SY);
        s.clip(new RoundRectangle2D.Float(0, 0, SW, SH, 40, 40));
        if (locked) drawLock(s);
        else {
            drawHome(s);
            if (app != null) {
                openAnim = clampF(openAnim + (closingApp ? -dt : dt) * 6, 0, 1);
                if (closingApp && openAnim == 0) { app = null; closingApp = false; }
                else {
                    Graphics2D a = (Graphics2D) s.create();
                    float k = ease(openAnim);
                    hits.clear();   // home icons underneath must not stay clickable
                    if (k < 1) {
                        a.translate(iconOrigin.x * (1 - k), iconOrigin.y * (1 - k));
                        a.scale(Math.max(k, .02), Math.max(k, .02));
                    }
                    fill(a, bg(), 0, 0, SW, SH, 0);
                    app.draw(a, dt);
                    a.dispose();
                }
            }
        }
        drawStatus(s);
        if (shade) drawShade(s);
        else if (!notes.isEmpty() && System.currentTimeMillis() < bannerUntil && !locked) drawBanner(s);
        fill(s, 0x000000, SW / 2 - 50, 8, 100, 24, 24);
        if (!locked) {
            fill(s, app == null ? 0xFFFFFF : fg(), SW / 2 - 60, SH - 10, 120, 5, 5);
            hit(SW / 2 - 70, SH - 22, 140, 22, this::goHome);
        }
        s.dispose();
        // fingers wrapped over the edges
        for (int i = 0; i < 4; i++) fill(g, 0xB88A69, 18, 380 + i * 62, 32, 50, 6);
        fill(g, 0xB88A69, SX + SW + 8, 520, 34, 110, 8);
    }

    // ------------------------------------------------------------------ system screens

    private void drawLock(Graphics2D g) {
        wallpaper(g);
        LocalDateTime t = LocalDateTime.now();
        center(g, t.format(DateTimeFormatter.ofPattern("EEEE, MMMM d", Locale.US)), SW / 2, 100, 18, 0xFFFFFF, false);
        center(g, t.format(DateTimeFormatter.ofPattern("h:mm", Locale.US)), SW / 2, 180, 82, 0xFFFFFF, true);
        for (int i = 0; i < Math.min(4, notes.size()); i++) card(g, notes.get(i), 220 + i * 70);
        center(g, "Swipe up or click here to unlock", SW / 2, SH - 40, 14, 0xFFFFFF, false);
        hit(0, SH - 80, SW, 80, () -> locked = false);
    }

    private void card(Graphics2D g, Note n, int y) {
        fill(g, 0xE6F2F2F7, 12, y, SW - 24, 62, 20);
        text(g, n.title, 26, y + 25, 15, 0x111111, true);
        text(g, fit(g, n.body, SW - 52), 26, y + 47, 14, 0x333333, false);
    }

    private void drawStatus(Graphics2D g) {
        int c = locked || app == null || shade ? 0xFFFFFF : fg();
        text(g, LocalTime.now().format(DateTimeFormatter.ofPattern("h:mm", Locale.US)), 24, 27, 15, c, true);
        int bars = net.online ? 4 : 1;  // signal bars show the MinePhone server connection
        for (int i = 0; i < 4; i++) fill(g, i < bars ? c : 0x888888, SW - 80 + i * 6, 26 - 4 - i * 3, 4, 4 + i * 3, 1);
        g.setColor(color(c));
        g.drawRoundRect(SW - 48, 15, 24, 12, 4, 4);
        fill(g, c, SW - 45, 18, 19, 7, 2);  // cosmetic battery
        if (music.playing()) text(g, "♪", SW - 98, 27, 15, c, true);
    }

    private void drawBanner(Graphics2D g) {
        Note n = notes.get(0);
        float k = ease(clampF((bannerUntil - System.currentTimeMillis()) / 300f, 0, 1));
        int y = (int) (-70 + 112 * k);
        card(g, n, y);
        hit(12, y, SW - 24, 62, () -> { bannerUntil = 0; if (n.app != null) launch(n.app); });
    }

    private void drawShade(Graphics2D g) {
        hits.clear();
        fill(g, 0xE0101018, 0, 0, SW, SH, 0);
        drawStatus(g);
        text(g, "Notifications", 20, 76, 24, 0xFFFFFF, true);
        button(g, "Clear", SW - 90, 55, 70, 30, 0x555560, notes::clear);
        if (notes.isEmpty()) center(g, "No notifications", SW / 2, 200, 15, 0xAAAAAA, false);
        for (int i = 0; i < Math.min(7, notes.size()); i++) {
            Note n = notes.get(i);
            int y = 100 + i * 70;
            card(g, n, y);
            hit(12, y, SW - 24, 62, () -> { shade = false; notes.remove(n); if (n.app != null) launch(n.app); });
        }
        button(g, "Close", SW / 2 - 50, SH - 70, 100, 34, 0x555560, () -> shade = false);
    }

    private void drawHome(Graphics2D g) {
        wallpaper(g);
        List<List<String>> pages = store.pages();
        page = clamp(page, 0, pages.size() - 1);
        if (!dragging && pressed != null && pressed.longPress != null && System.currentTimeMillis() - downAt > 600) {
            pressed.longPress.run();
            pressed = null;
        }
        List<String> items = pages.get(page);
        for (int i = 0; i < items.size(); i++) {
            String item = items.get(i);
            if (item.equals(held)) continue;
            icon(g, item, 18 + (i % 4) * 80, 62 + (i / 4) * 96);
        }
        for (int i = 0; i < pages.size(); i++)
            fill(g, i == page ? 0xFFFFFF : 0x80FFFFFF, SW / 2 - pages.size() * 7 + i * 14, SH - 130, 8, 8, 8);
        fill(g, 0x60FFFFFF, 10, SH - 112, SW - 20, 90, 34);
        String[] dock = {"calls", "messages", "music", "settings"};
        for (int i = 0; i < dock.length; i++) appIcon(g, apps.get(dock[i]), 24 + i * 80, SH - 97, false, null);
        if (arranging) button(g, "Done arranging", SW / 2 - 75, SH - 170, 150, 32, 0x0A84FF, () -> arranging = false);
        if (held != null) icon(g, held, dragX - 30, dragY - 30);
        if (openFolder != null) drawFolder(g);
    }

    private void icon(Graphics2D g, String item, int x, int y) {
        Runnable hold = () -> { arranging = true; held = item; };
        if (item.startsWith("folder:")) {
            String[] p = item.split(":", 3);
            fill(g, 0x80FFFFFF, x, y, 60, 60, 16);
            String[] ids = p[2].split(",");
            for (int i = 0; i < Math.min(9, ids.length); i++) {
                App a = apps.get(ids[i]);
                if (a != null) fill(g, a.color, x + 7 + (i % 3) * 16, y + 7 + (i / 3) * 16, 14, 14, 4);
            }
            center(g, p[1], x + 30, y + 76, 12, 0xFFFFFF, false);
            hit(x, y, 60, 76, () -> openFolder = item, hold);
        } else if (apps.containsKey(item)) appIcon(g, apps.get(item), x, y, true, hold);
        if (arranging && held == null) hit(x, y, 60, 76, () -> {}, hold);
    }

    private void appIcon(Graphics2D g, App a, int x, int y, boolean label, Runnable hold) {
        g.setPaint(new GradientPaint(x, y, color(a.color).brighter(), x, y + 60, color(a.color)));
        g.fillRoundRect(x, y, 60, 60, 28, 28);
        center(g, a.glyph, x + 30, y + 41, 30, 0xFFFFFF, true);
        if (label) center(g, a.name, x + 30, y + 76, 12, 0xFFFFFF, false);
        hit(x, y, 60, 60, () -> { iconOrigin = new Point(x + 30, y + 30); launch(a.id); }, hold);
    }

    private void drawFolder(Graphics2D g) {
        hits.clear();
        String item = openFolder;
        String[] p = item.split(":", 3);
        fill(g, 0xA0000000, 0, 0, SW, SH, 0);
        center(g, p[1], SW / 2, 180, 28, 0xFFFFFF, true);
        fill(g, 0x70FFFFFF, 20, 205, SW - 40, 300, 36);
        hit(0, 0, SW, SH, () -> openFolder = null);
        String[] ids = p[2].split(",");
        for (int i = 0; i < ids.length; i++) {
            App a = apps.get(ids[i]);
            if (a == null) continue;
            int x = 45 + (i % 3) * 95, y = 235 + (i / 3) * 90;
            appIcon(g, a, x, y, true, null);
            if (arranging) hit(x, y, 60, 76, () -> { store.takeFromFolder(item, a.id); openFolder = null; });
        }
        if (arranging) center(g, "Click an app to take it out", SW / 2, 540, 14, 0xFFFFFF, false);
    }

    private void drop(int x, int y) {
        String item = held;
        held = null;
        if (!dragging) return;
        int target = -1;
        int col = (x - 8) / 80, row = (y - 52) / 96;
        if (x >= 8 && y >= 52 && col < 4) target = row * 4 + col;
        store.move(item, page, target, x < 15 ? -1 : x > SW - 15 ? 1 : 0);
    }

    // ------------------------------------------------------------------ system actions

    void launch(String id) {
        App a = apps.get(id);
        if (a == null || !store.installed(id)) return;
        app = a;
        openFolder = null;
        shade = false;
        arranging = false;
        closingApp = false;
        openAnim = 0;
        focus = null;
        a.opened();
    }

    void goHome() { focus = null; shade = false; openFolder = null; if (app != null) closingApp = true; else page = 0; }

    void notify(String title, String body, String appId) {
        notes.add(0, new Note(title, body, appId));
        while (notes.size() > 30) notes.remove(notes.size() - 1);
        bannerUntil = System.currentTimeMillis() + 4000;
    }

    void later(Runnable r) { tasks.add(r); }

    <T> void async(Callable<T> work, Consumer<T> done) {
        worker.submit(() -> {
            try { T v = work.call(); later(() -> done.accept(v)); }
            catch (Exception e) { later(() -> notify("MinePhone", e.getMessage() == null ? e.toString() : e.getMessage(), null)); }
        });
    }

    void open(String url) {
        if (url.startsWith("https://") || url.startsWith("http://")) { host.openUrl(url); notify("Browser", "Opened in your web browser", null); }
    }

    // ------------------------------------------------------------------ calls

    void startCall(String peer) {
        if (callState != null) return;
        if (!net.online) { notify("Calls", "Not connected to a MinePhone server", "settings"); return; }
        callPeer = peer;
        callState = "calling";
        net.send("call", "to", peer);
        launch("calls");
    }

    void answerCall() { if ("incoming".equals(callState)) { net.send("accept"); beginCall(); } }

    private void beginCall() {
        callState = "active";
        callStart = System.currentTimeMillis();
        music.pause();
        voice.start();
    }

    void endCall(boolean tellServer) {
        if (callState == null) return;
        if (tellServer) net.send("hangup");
        store.log("calls", callPeer + "  •  " + stamp(System.currentTimeMillis()));
        callState = null;
        voice.stop();
    }

    private void onServer(JsonObject m) {
        switch (str(m, "type")) {
            case "welcome" -> {
                store.root.add("serverContacts", m.get("contacts"));
                store.root.add("groups", m.get("groups"));
                store.root.add("messages", m.get("history"));
                for (JsonElement e : m.getAsJsonArray("online")) net.presence.add(e.getAsString());
                for (JsonElement e : store.arr("contacts")) net.send("contact_add", "user", e.getAsString());
                store.dirty = true;
            }
            case "presence" -> { if (m.get("online").getAsBoolean()) net.presence.add(str(m, "user")); else net.presence.remove(str(m, "user")); }
            case "msg" -> {
                store.arr("messages").add(m);
                while (store.arr("messages").size() > 1000) store.arr("messages").remove(0);
                store.dirty = true;
                if (!str(m, "from").equals(store.str("user"))) notify(str(m, "from"), str(m, "text"), "messages");
            }
            case "group" -> {
                JsonArray groups = store.arr("groups");
                for (int i = groups.size() - 1; i >= 0; i--) if (str(groups.get(i).getAsJsonObject(), "id").equals(str(m, "id"))) groups.remove(i);
                groups.add(m);
                store.dirty = true;
            }
            case "incoming" -> {
                callPeer = str(m, "from");
                callState = "incoming";
                notify("Incoming call", callPeer, "calls");
            }
            case "accepted" -> { if ("calling".equals(callState)) beginCall(); }
            case "ended" -> { if (callState != null) { notify("Call ended", str(m, "reason"), null); endCall(false); } }
            case "audio" -> { if ("active".equals(callState)) voice.play(Base64.getDecoder().decode(str(m, "d"))); }
            case "game" -> ((ChessApp) apps.get("chess")).onNet(str(m, "from"), m.getAsJsonObject("data"));
            case "yt_result" -> {
                if (str(m, "tag").equals("playlist")) ((MusicApp) apps.get("music")).imported(m);
                else ((YouTubeApp) apps.get("youtube")).results(m);
            }
            case "ai_delta", "ai_done" -> ((AIApp) apps.get("ai")).onNet(m);
            case "error" -> notify("MinePhone server", str(m, "text"), null);
            default -> { }
        }
    }

    // ------------------------------------------------------------------ drawing helpers

    boolean dark() { return store.root.get("dark").getAsBoolean(); }
    int bg() { return dark() ? 0x000000 : 0xF2F2F7; }
    int fg() { return dark() ? 0xFFFFFF : 0x111111; }
    int panel() { return dark() ? 0x1C1C1E : 0xFFFFFF; }

    static Color color(int c) { return (c >>> 24) == 0 ? new Color(c) : new Color(c, true); }
    static void fill(Graphics2D g, int c, int x, int y, int w, int h, int arc) {
        g.setColor(color(c));
        g.fillRoundRect(x, y, w, h, arc, arc);
    }
    static Font font(int size, boolean bold) { return new Font(Font.SANS_SERIF, bold ? Font.BOLD : Font.PLAIN, size); }
    static void text(Graphics2D g, String s, int x, int y, int size, int c, boolean bold) {
        g.setFont(font(size, bold));
        g.setColor(color(c));
        g.drawString(s, x, y);
    }
    static void center(Graphics2D g, String s, int cx, int y, int size, int c, boolean bold) {
        g.setFont(font(size, bold));
        text(g, s, cx - g.getFontMetrics().stringWidth(s) / 2, y, size, c, bold);
    }
    static String fit(Graphics2D g, String s, int width) {
        FontMetrics f = g.getFontMetrics();
        if (f.stringWidth(s) <= width) return s;
        while (!s.isEmpty() && f.stringWidth(s + "…") > width) s = s.substring(0, s.length() - 1);
        return s + "…";
    }
    static List<String> wrap(Graphics2D g, String s, int width) {
        List<String> out = new ArrayList<>();
        for (String para : s.split("\n", -1)) {
            StringBuilder line = new StringBuilder();
            for (String word : para.split(" ")) {
                if (line.length() > 0 && g.getFontMetrics().stringWidth(line + " " + word) > width) { out.add(line.toString()); line.setLength(0); }
                if (line.length() > 0) line.append(' ');
                for (char ch : word.toCharArray()) {
                    if (g.getFontMetrics().stringWidth(line.toString() + ch) > width) { out.add(line.toString()); line.setLength(0); }
                    line.append(ch);
                }
            }
            out.add(line.toString());
        }
        return out;
    }

    void hit(int x, int y, int w, int h, Runnable action) { hit(x, y, w, h, action, null); }
    void hit(int x, int y, int w, int h, Runnable action, Runnable longPress) { hits.add(new Hit(new Rectangle(x, y, w, h), action, longPress)); }
    private Hit hitAt(int x, int y) {
        for (int i = hits.size() - 1; i >= 0; i--) if (hits.get(i).r.contains(x, y)) return hits.get(i);
        return null;
    }
    void button(Graphics2D g, String label, int x, int y, int w, int h, int c, Runnable action) {
        fill(g, c, x, y, w, h, 18);
        g.setFont(font(14, true));
        center(g, fit(g, label, w - 8), x + w / 2, y + h / 2 + 5, 14, 0xFFFFFF, true);
        hit(x, y, w, h, action);
    }
    void field(Graphics2D g, Field f, int x, int y, int w) {
        fill(g, panel(), x, y, w, 36, 18);
        g.setColor(color(focus == f ? 0x0A84FF : 0x888888));
        g.drawRoundRect(x, y, w, 36, 18, 18);
        g.setFont(font(14, false));
        String s = f.text;
        while (g.getFontMetrics().stringWidth(s) > w - 30) s = s.substring(1);
        if (f.text.isEmpty() && focus != f) text(g, f.hint, x + 12, y + 23, 14, 0x888888, false);
        else text(g, s + (focus == f && System.currentTimeMillis() / 500 % 2 == 0 ? "|" : ""), x + 12, y + 23, 14, fg(), false);
        hits.add(new Hit(new Rectangle(x, y, w, 36), () -> focus = f, null));
    }

    private void wallpaper(Graphics2D g) {
        String w = store.str("wallpaper");
        if (w.startsWith("file:")) {
            BufferedImage img = images.computeIfAbsent(w, k -> {
                try { return ImageIO.read(dir.resolve("wallpapers").resolve(Path.of(k.substring(5)).getFileName()).toFile()); }
                catch (Exception e) { return null; }
            });
            if (img != null) {
                double s = Math.max(SW / (double) img.getWidth(), SH / (double) img.getHeight());
                g.drawImage(img, (int) (SW - img.getWidth() * s) / 2, (int) (SH - img.getHeight() * s) / 2,
                        (int) Math.ceil(img.getWidth() * s), (int) Math.ceil(img.getHeight() * s), null);
                return;
            }
        }
        int[][] gradients = {{0x1E3C72, 0xB06AB3}, {0x0F2027, 0x2C7744}, {0xF7971E, 0x8E2DE2}, {0x232526, 0x414345}};
        int i = w.startsWith("g") ? clamp(w.charAt(1) - '0', 0, 3) : 0;
        g.setPaint(new GradientPaint(0, 0, color(gradients[i][0]), SW, SH, color(gradients[i][1])));
        g.fillRect(0, 0, SW, SH);
    }

    /** Remote image (thumbnail), loaded in the background. Only HTTPS from YouTube's image hosts. */
    BufferedImage remoteImage(String url) {
        if (url == null || url.isEmpty()) return null;
        if (images.containsKey(url)) return images.get(url);
        images.put(url, null);
        String h = URI.create(url).getHost();
        if (url.startsWith("https://") && h != null && (h.endsWith(".ytimg.com") || h.endsWith(".ggpht.com")))
            async(() -> {
                try (InputStream in = URI.create(url).toURL().openStream()) { return ImageIO.read(new ByteArrayInputStream(in.readNBytes(2_000_000))); }
            }, img -> images.put(url, img));
        return null;
    }

    // ------------------------------------------------------------------ small types

    record Hit(Rectangle r, Runnable action, Runnable longPress) {}
    record Note(String title, String body, String app) {}
    static final class Field {
        String text = "", hint;
        int max = 500;
        Runnable submit;
        Field(String hint) { this.hint = hint; }
        String take() { String t = text.trim(); text = ""; return t; }
    }

    abstract class App {
        final String id, name, glyph, category, about;
        final int color, version = 1;
        int scroll, maxScroll;
        App(String id, String name, String glyph, int color, String category, String about) {
            this.id = id; this.name = name; this.glyph = glyph; this.color = color; this.category = category; this.about = about;
        }
        abstract void draw(Graphics2D g, float dt);
        void opened() {}
        void key(int code) {}
        void down(int x, int y) {}
        /** Return true to consume the drag (games); false lets it scroll. */
        boolean drag(int x, int y) { return false; }
        void up(int x, int y) {}
        void scrollBy(int dy) { scroll = clamp(scroll + dy, 0, maxScroll); }
        void title(Graphics2D g, String t) { text(g, t, 18, 76, 28, fg(), true); }
        /** One list row; skipped when scrolled outside [top, bottom]. */
        void row(Graphics2D g, int y, int top, int bottom, String main, String sub, Runnable action) {
            if (y < top || y + 52 > bottom) return;
            fill(g, panel(), 12, y, SW - 24, 52, 16);
            g.setFont(font(15, true));
            text(g, fit(g, main, SW - 130), 26, y + (sub == null ? 32 : 23), 15, fg(), true);
            g.setFont(font(12, false));
            if (sub != null) text(g, fit(g, sub, SW - 130), 26, y + 41, 12, 0x888888, false);
            if (action != null) hit(12, y, SW - 24, 52, action);
        }
    }

    // ------------------------------------------------------------------ contacts, messages, calls

    List<String> contacts() {
        List<String> out = new ArrayList<>();
        for (JsonElement e : store.arr("contacts")) out.add(e.getAsString());
        return out;
    }
    String status(String user) { return !net.online ? "Unknown" : net.presence.contains(user) ? "● Online" : "Offline"; }

    final class ContactsApp extends App {
        final Field name = new Field("MinePhone username");
        ContactsApp() {
            super("contacts", "Contacts", "@", 0x8E8E93, "Communication", "People you can message and call");
            name.max = 16;
            name.submit = this::add;
        }
        void add() {
            String n = name.take();
            if (!n.matches("[A-Za-z0-9_]{3,16}") || contacts().contains(n)) return;
            store.arr("contacts").add(n);
            store.dirty = true;
            net.send("contact_add", "user", n);
        }
        void draw(Graphics2D g, float dt) {
            title(g, "Contacts");
            field(g, name, 12, 92, SW - 90);
            button(g, "Add", SW - 70, 94, 58, 32, 0x0A84FF, this::add);
            text(g, "You are " + store.str("user") + ". Both people must add each other.", 16, 150, 11, 0x888888, false);
            List<String> list = contacts();
            maxScroll = Math.max(0, list.size() * 58 - 480);
            for (int i = 0; i < list.size(); i++) {
                String c = list.get(i);
                int y = 162 + i * 58 - scroll;
                row(g, y, 155, SH - 20, c, status(c), null);
                if (y < 155 || y > SH - 72) continue;
                button(g, "Call", SW - 130, y + 11, 52, 30, 0x34C759, () -> startCall(c));
                button(g, "Remove", SW - 74, y + 11, 58, 30, 0xFF3B30, () -> {
                    JsonArray a = store.arr("contacts");
                    for (int k = a.size() - 1; k >= 0; k--) if (a.get(k).getAsString().equals(c)) a.remove(k);
                    store.dirty = true;
                    net.send("contact_remove", "user", c);
                });
            }
        }
    }

    final class MessagesApp extends App {
        String chat, chatName;       // chat: username or group id ("#...")
        boolean newGroup;
        final Set<String> picked = new LinkedHashSet<>();
        final Field input = new Field("Message"), groupName = new Field("Group name");
        MessagesApp() {
            super("messages", "Messages", "✉", 0x34C759, "Communication", "Direct and group chats");
            input.submit = this::send;
        }
        void send() {
            if (!net.online) { PhoneCore.this.notify("Messages", "Not connected. Message not sent.", null); return; }
            String t = input.take();
            if (!t.isEmpty()) { net.send("msg", "to", chat, "text", t); scroll = 0; }
        }
        List<JsonObject> thread(String key) {
            List<JsonObject> out = new ArrayList<>();
            String me = store.str("user");
            for (JsonElement e : store.arr("messages")) {
                JsonObject m = e.getAsJsonObject();
                String to = str(m, "to"), from = str(m, "from");
                if (key.startsWith("#") ? to.equals(key) : (from.equals(key) && to.equals(me)) || (from.equals(me) && to.equals(key))) out.add(m);
            }
            return out;
        }
        void draw(Graphics2D g, float dt) {
            if (chat != null) { drawChat(g); return; }
            title(g, newGroup ? "New group" : "Messages");
            button(g, newGroup ? "Cancel" : "+ Group", SW - 100, 52, 86, 30, 0x0A84FF, () -> { newGroup = !newGroup; picked.clear(); scroll = 0; });
            int top = 96;
            if (newGroup) {
                field(g, groupName, 12, 92, SW - 100);
                button(g, "Create", SW - 80, 94, 68, 32, 0x34C759, () -> {
                    String n = groupName.take();
                    if (n.isEmpty() || picked.isEmpty() || !net.online) return;
                    JsonArray members = new JsonArray();
                    picked.forEach(members::add);
                    JsonObject m = json("type", "group_create", "name", n);
                    m.add("members", members);
                    net.send(m);
                    newGroup = false;
                });
                top = 140;
            }
            List<String[]> rows = new ArrayList<>();
            if (!newGroup) for (JsonElement e : store.arr("groups")) rows.add(new String[]{str(e.getAsJsonObject(), "id"), str(e.getAsJsonObject(), "name")});
            for (String c : contacts()) rows.add(new String[]{c, c});
            maxScroll = Math.max(0, rows.size() * 58 - 500);
            for (int i = 0; i < rows.size(); i++) {
                String key = rows.get(i)[0], label = rows.get(i)[1];
                List<JsonObject> t = newGroup ? List.of() : thread(key);
                String sub = !t.isEmpty() ? str(t.get(t.size() - 1), "text") : key.startsWith("#") ? "Group" : status(key);
                row(g, top + i * 58 - scroll, top, SH - 20, (picked.contains(key) ? "✓ " : "") + label, sub, () -> {
                    if (newGroup) { if (!picked.remove(key)) picked.add(key); }
                    else { chat = key; chatName = label; scroll = 0; }
                });
            }
            if (rows.isEmpty()) center(g, "Add people in the Contacts app first", SW / 2, 300, 14, 0x888888, false);
        }
        void drawChat(Graphics2D g) {
            button(g, "‹ Back", 12, 50, 70, 30, 0x8E8E93, () -> { chat = null; scroll = 0; });
            center(g, chatName, SW / 2 + 10, 71, 17, fg(), true);
            if (!chat.startsWith("#")) button(g, "Call", SW - 68, 50, 56, 30, 0x34C759, () -> startCall(chat));
            Graphics2D c = (Graphics2D) g.create();
            c.clipRect(0, 90, SW, SH - 160);
            // newest at the bottom; scroll moves back in time
            int y = SH - 76 + scroll, total = 0;
            List<JsonObject> t = thread(chat);
            for (int i = t.size() - 1; i >= 0; i--) {
                JsonObject m = t.get(i);
                boolean mine = str(m, "from").equals(store.str("user"));
                c.setFont(font(14, false));
                List<String> lines = wrap(c, str(m, "text"), 220);
                int h = lines.size() * 18 + 14;
                y -= h + 18;
                total += h + 18;
                int x = mine ? SW - 256 : 12;
                fill(c, mine ? 0x0A84FF : panel(), x, y, 244, h, 22);
                for (int k = 0; k < lines.size(); k++) text(c, lines.get(k), x + 12, y + 21 + k * 18, 14, mine ? 0xFFFFFF : fg(), false);
                text(c, (mine ? "" : str(m, "from") + "  ") + stamp(m.get("ts").getAsLong()), x + 8, y + h + 13, 10, 0x888888, false);
            }
            maxScroll = Math.max(0, total - (SH - 180));
            c.dispose();
            field(g, input, 12, SH - 62, SW - 90);
            button(g, "Send", SW - 70, SH - 60, 58, 32, 0x0A84FF, this::send);
        }
        @Override void scrollBy(int dy) { super.scrollBy(chat != null ? -dy : dy); }
    }

    final class CallsApp extends App {
        CallsApp() { super("calls", "Phone", "✆", 0x30B94D, "Communication", "Voice calls between MinePhone users"); }
        void draw(Graphics2D g, float dt) {
            if (callState != null) {
                center(g, callPeer, SW / 2, 180, 32, fg(), true);
                long secs = (System.currentTimeMillis() - callStart) / 1000;
                String s = callState.equals("active") ? String.format("%02d:%02d", secs / 60, secs % 60)
                        : callState.equals("calling") ? "Calling…" : "Incoming call";
                center(g, s, SW / 2, 220, 18, 0x888888, false);
                if (voice.problem != null) center(g, voice.problem, SW / 2, 260, 12, 0xFF3B30, false);
                if (callState.equals("incoming")) {
                    button(g, "Decline", 40, 520, 110, 56, 0xFF3B30, () -> endCall(true));
                    button(g, "Accept", SW - 150, 520, 110, 56, 0x34C759, PhoneCore.this::answerCall);
                } else {
                    if (callState.equals("active")) button(g, voice.muted ? "Unmute" : "Mute", SW / 2 - 55, 430, 110, 50, 0x8E8E93, () -> voice.muted = !voice.muted);
                    button(g, "Hang up", SW / 2 - 55, 520, 110, 56, 0xFF3B30, () -> endCall(true));
                }
                return;
            }
            title(g, "Phone");
            List<String> list = contacts();
            JsonArray log = store.arr("calls");
            maxScroll = Math.max(0, (list.size() + log.size()) * 58 - 440);
            int y = 96 - scroll;
            for (String c : list) { row(g, y, 90, SH - 20, c, status(c) + " — click to call", () -> startCall(c)); y += 58; }
            if (log.size() > 0 && y > 90 && y < SH - 40) text(g, "Recent", 18, y + 22, 16, fg(), true);
            y += 34;
            for (int i = log.size() - 1; i >= 0; i--, y += 58) row(g, y, 90, SH - 20, log.get(i).getAsString(), null, null);
        }
    }

    // ------------------------------------------------------------------ music

    static final class Track {
        String title, artist, source, art;   // source: file path, direct audio URL, or web page
        Track(String title, String artist, String source, String art) { this.title = title; this.artist = artist; this.source = source; this.art = art; }
        boolean web() { return source.startsWith("https://www.youtube.com/"); }
    }

    final class Music {
        final List<Track> queue = new ArrayList<>();
        int index = -1, repeat;      // 0 off, 1 all, 2 one
        boolean shuffle;
        volatile boolean paused;
        private volatile int generation;
        private volatile boolean running;
        float volume = 0.8f;

        boolean playing() { return running && !paused; }
        Track current() { return index >= 0 && index < queue.size() ? queue.get(index) : null; }
        void play(List<Track> list, int i) { queue.clear(); queue.addAll(list); start(i); }
        void pause() { paused = true; }
        void toggle() { if (running) paused = !paused; else if (current() != null) start(index); }
        void stop() { generation++; running = false; }
        void next(boolean automatic) {
            if (queue.isEmpty()) return;
            if (automatic && repeat == 2) { start(index); return; }
            int n = shuffle && queue.size() > 1 ? (index + 1 + new Random().nextInt(queue.size() - 1)) % queue.size() : index + 1;
            if (n >= queue.size()) { if (automatic && repeat == 0) { stop(); return; } n = 0; }
            start(n);
        }
        void previous() { if (!queue.isEmpty()) start((index - 1 + queue.size()) % queue.size()); }

        private void start(int i) {
            stop();
            index = i;
            Track t = current();
            if (t == null) return;
            store.recent(t);
            if (t.web()) { open(t.source); return; }
            final int gen = ++generation;
            paused = false;
            running = true;
            daemon(() -> stream(t, gen), "minephone-music").start();
        }

        private AudioInputStream openAudio(Track t) throws Exception {
            boolean url = t.source.startsWith("https://");
            if (t.source.toLowerCase(Locale.ROOT).endsWith(".ogg")) {
                if (url) throw new IOException("Remote OGG is not supported; download it into the music folder");
                AudioInputStream a = host.decodeOgg(Path.of(t.source));
                if (a == null) throw new IOException("Could not decode OGG");
                return a;
            }
            InputStream in = url ? URI.create(t.source).toURL().openStream() : Files.newInputStream(Path.of(t.source));
            return AudioSystem.getAudioInputStream(new BufferedInputStream(in));
        }

        private void stream(Track t, int gen) {
            try (AudioInputStream raw = openAudio(t)) {
                AudioFormat f = raw.getFormat();
                AudioFormat pcm = new AudioFormat(f.getSampleRate(), 16, f.getChannels(), true, false);
                try (AudioInputStream in = AudioSystem.getAudioInputStream(pcm, raw); SourceDataLine line = AudioSystem.getSourceDataLine(pcm)) {
                    line.open(pcm);
                    line.start();
                    byte[] buf = new byte[4096 * pcm.getFrameSize()];
                    int n;
                    while (gen == generation && (n = in.read(buf)) > 0) {
                        while (paused && gen == generation) Thread.sleep(50);
                        float v = volume;
                        for (int i = 0; i + 1 < n; i += 2) {
                            int s = (short) ((buf[i] & 255) | (buf[i + 1] << 8));
                            s = (int) (s * v);
                            buf[i] = (byte) s;
                            buf[i + 1] = (byte) (s >> 8);
                        }
                        line.write(buf, 0, n);
                    }
                    if (gen == generation) line.drain();
                }
                later(() -> { if (gen == generation) next(true); });
            } catch (Exception e) {
                later(() -> { if (gen == generation) { running = false; PhoneCore.this.notify("Music", "Can't play " + t.title + ": " + e.getMessage(), "music"); } });
            }
        }

        List<Track> library() {
            List<Track> out = new ArrayList<>();
            try (var files = Files.list(dir.resolve("music"))) {
                files.sorted().forEach(p -> {
                    String n = p.getFileName().toString();
                    if (!n.toLowerCase(Locale.ROOT).matches(".*\\.(wav|ogg|aiff|aif|au)")) return;
                    String base = n.substring(0, n.lastIndexOf('.'));
                    String[] parts = base.split(" - ", 2);   // "Artist - Title.ogg"
                    Path art = p.resolveSibling(base + ".png");
                    out.add(new Track(parts[parts.length - 1], parts.length == 2 ? parts[0] : "Unknown artist", p.toString(), Files.exists(art) ? art.toString() : ""));
                });
            } catch (IOException e) { PhoneCore.this.notify("Music", "Can't read the music folder", null); }
            return out;
        }
    }

    /** Parse an M3U playlist. Only direct HTTPS audio files (WAV/AIFF/AU) are kept. */
    static List<Track> parseM3u(String body) {
        List<Track> out = new ArrayList<>();
        String info = null;
        for (String line : body.split("\r?\n")) {
            line = line.trim();
            if (line.startsWith("#EXTINF:")) info = line.substring(line.indexOf(',') + 1);
            else if (line.startsWith("https://") && line.toLowerCase(Locale.ROOT).matches("[^?]+\\.(wav|aiff|aif|au)(\\?.*)?")) {
                String[] p = (info == null ? line.substring(line.lastIndexOf('/') + 1) : info).split(" - ", 2);
                out.add(new Track(p[p.length - 1], p.length == 2 ? p[0] : "Unknown artist", line, ""));
                info = null;
            } else if (!line.startsWith("#")) info = null;
        }
        return out;
    }

    static String youtubePlaylistId(String link) {
        var m = java.util.regex.Pattern.compile("^https://(?:www\\.|music\\.|m\\.)?youtube\\.com/.*[?&]list=([A-Za-z0-9_-]+)").matcher(link);
        return m.find() ? m.group(1) : null;
    }

    final class MusicApp extends App {
        int tab;                     // 0 library, 1 playlists, 2 recent
        List<Track> shown = new ArrayList<>();
        final Field link = new Field("Paste YouTube or M3U playlist link");
        MusicApp() {
            super("music", "Music", "♫", 0xFA2D55, "Media", "Local music and playlists");
            link.max = 400;
            link.submit = this::importLink;
        }
        @Override void opened() { tab(0); }
        void tab(int t) {
            tab = t;
            scroll = 0;
            shown = t == 0 ? music.library() : t == 2 ? store.tracks(store.arr("recent")) : new ArrayList<>();
        }
        void importLink() {
            String l = link.text.trim();
            String yt = youtubePlaylistId(l);
            if (yt != null) {
                if (!net.online) { PhoneCore.this.notify("Music", "YouTube import needs a MinePhone server with a YouTube key", null); return; }
                net.send("yt", "tag", "playlist", "playlist", yt);
                link.text = "";
            } else if (l.startsWith("https://") && l.split("\\?")[0].toLowerCase(Locale.ROOT).matches(".*\\.m3u8?")) {
                link.text = "";
                async(() -> {
                    try (InputStream in = URI.create(l).toURL().openStream()) { return parseM3u(new String(in.readNBytes(1_000_000), StandardCharsets.UTF_8)); }
                }, tracks -> {
                    if (tracks.isEmpty()) PhoneCore.this.notify("Music", "No playable WAV/AIFF tracks in that playlist", null);
                    else save(l.substring(l.lastIndexOf('/') + 1).split("\\?")[0], tracks);
                });
            } else PhoneCore.this.notify("Music", "Unsupported link. Only YouTube and M3U playlists can be imported.", null);
        }
        void imported(JsonObject m) {
            List<Track> t = new ArrayList<>();
            for (JsonElement e : m.getAsJsonArray("items")) {
                JsonObject o = e.getAsJsonObject();
                t.add(new Track(str(o, "title"), str(o, "channel"), "https://www.youtube.com/watch?v=" + str(o, "id"), str(o, "thumb")));
            }
            if (!t.isEmpty()) save("YouTube playlist " + (store.obj("playlists").size() + 1), t);
        }
        void save(String name, List<Track> t) {
            store.obj("playlists").add(name, store.json(t));
            store.dirty = true;
            PhoneCore.this.notify("Music", "Saved " + name + " (" + t.size() + " tracks)", "music");
        }
        void draw(Graphics2D g, float dt) {
            title(g, "Music");
            String[] tabs = {"Library", "Playlists", "Recent"};
            for (int i = 0; i < 3; i++) { int t = i; button(g, tabs[i], 12 + i * 107, 90, 100, 30, tab == i ? 0xFA2D55 : 0x8E8E93, () -> tab(t)); }
            int top = 130;
            if (tab == 1) {
                field(g, link, 12, 130, SW - 100);
                button(g, "Import", SW - 80, 132, 68, 32, 0x0A84FF, this::importLink);
                top = 176;
            }
            int bottom = SH - 190, y = top - scroll, count = 0;
            if (tab == 1 && shown.isEmpty()) {
                for (String name : store.obj("playlists").keySet()) {
                    row(g, y, top, bottom, name, store.obj("playlists").getAsJsonArray(name).size() + " tracks",
                            () -> { shown = store.tracks(store.obj("playlists").getAsJsonArray(name)); scroll = 0; });
                    y += 58;
                    count++;
                }
            } else {
                for (int i = 0; i < shown.size(); i++, y += 58, count++) {
                    int n = i;
                    Track t = shown.get(i);
                    row(g, y, top, bottom, t.title, t.artist + (t.web() ? " • opens in browser" : ""), () -> music.play(shown, n));
                    if (y >= top && y + 52 <= bottom) art(g, t, SW - 62, y + 5, 42);
                }
            }
            maxScroll = Math.max(0, count * 58 - (bottom - top));
            if (count == 0) {
                center(g, tab == 0 ? "Put WAV or OGG files in" : "Nothing here yet", SW / 2, 270, 14, 0x888888, false);
                if (tab == 0) center(g, "config/minephone/music", SW / 2, 292, 14, 0x888888, true);
            }
            // player
            fill(g, panel(), 8, SH - 184, SW - 16, 160, 24);
            Track t = music.current();
            art(g, t, 22, SH - 172, 52);
            g.setFont(font(15, true));
            text(g, t == null ? "Not playing" : fit(g, t.title, 230), 86, SH - 150, 15, fg(), true);
            g.setFont(font(12, false));
            if (t != null) text(g, fit(g, t.artist, 230), 86, SH - 130, 12, 0x888888, false);
            button(g, "◀◀", 50, SH - 108, 66, 36, 0x8E8E93, music::previous);
            button(g, music.playing() ? "Pause" : "Play", 130, SH - 108, 80, 36, 0xFA2D55, music::toggle);
            button(g, "▶▶", 224, SH - 108, 66, 36, 0x8E8E93, () -> music.next(false));
            button(g, "Shuffle", 20, SH - 64, 74, 28, music.shuffle ? 0xFA2D55 : 0x8E8E93, () -> music.shuffle = !music.shuffle);
            button(g, new String[]{"No repeat", "Repeat all", "Repeat one"}[music.repeat], 100, SH - 64, 100, 28, music.repeat > 0 ? 0xFA2D55 : 0x8E8E93, () -> music.repeat = (music.repeat + 1) % 3);
            button(g, "−", 208, SH - 64, 40, 28, 0x8E8E93, () -> music.volume = Math.max(0, music.volume - .1f));
            text(g, Math.round(music.volume * 100) + "%", 254, SH - 45, 12, fg(), false);
            button(g, "+", 290, SH - 64, 34, 28, 0x8E8E93, () -> music.volume = Math.min(1, music.volume + .1f));
        }
        void art(Graphics2D g, Track t, int x, int y, int size) {
            BufferedImage img = null;
            if (t != null && t.art.startsWith("https://")) img = remoteImage(t.art);
            else if (t != null && !t.art.isEmpty()) img = images.computeIfAbsent(t.art, p -> { try { return ImageIO.read(new File(p)); } catch (IOException e) { return null; } });
            if (img != null) g.drawImage(img, x, y, size, size, null);
            else { fill(g, 0xFA2D55, x, y, size, size, 10); center(g, "♫", x + size / 2, y + size / 2 + 8, 22, 0xFFFFFF, true); }
        }
    }

    // ------------------------------------------------------------------ video

    final class YouTubeApp extends App {
        final Field search = new Field("Search YouTube");
        JsonArray items = new JsonArray();
        boolean loading;
        YouTubeApp() {
            super("youtube", "YouTube", "▶", 0xFF0000, "Media", "Search here, watch in your browser");
            search.submit = () -> query(search.text.trim());
        }
        void query(String q) {
            if (!net.online) { open(q.isEmpty() ? "https://www.youtube.com/" : "https://www.youtube.com/results?search_query=" + enc(q)); return; }
            loading = true;
            net.send("yt", "tag", "search", "q", q);
        }
        void results(JsonObject m) { items = m.getAsJsonArray("items"); loading = false; scroll = 0; }
        void draw(Graphics2D g, float dt) {
            title(g, "YouTube");
            field(g, search, 12, 90, SW - 90);
            button(g, "Go", SW - 70, 92, 58, 32, 0xFF0000, search.submit);
            button(g, "Popular", 12, 134, 90, 30, 0x8E8E93, () -> query(""));
            button(g, "Open youtube.com", 110, 134, 160, 30, 0x8E8E93, () -> open("https://www.youtube.com/"));
            Graphics2D c = (Graphics2D) g.create();
            c.clipRect(0, 174, SW, SH - 200);
            int y = 174 - scroll;
            for (JsonElement e : items) {
                JsonObject o = e.getAsJsonObject();
                if (y > 60 && y < SH - 60) {
                    BufferedImage img = remoteImage(str(o, "thumb"));
                    fill(c, 0x555555, 12, y, 128, 72, 8);
                    if (img != null) c.drawImage(img, 12, y, 128, 72, null);
                    c.setFont(font(13, true));
                    List<String> lines = wrap(c, str(o, "title"), 175);
                    for (int i = 0; i < Math.min(3, lines.size()); i++) text(c, lines.get(i), 150, y + 16 + i * 17, 13, fg(), true);
                    text(c, clip(str(o, "channel"), 26), 150, y + 70, 11, 0x888888, false);
                    if (y >= 150) hit(12, y, SW - 24, 76, () -> open("https://www.youtube.com/watch?v=" + enc(str(o, "id"))));
                }
                y += 88;
            }
            c.dispose();
            maxScroll = Math.max(0, items.size() * 88 - (SH - 200));
            if (items.isEmpty()) center(g, loading ? "Loading…" : "Videos play in your web browser", SW / 2, 300, 14, 0x888888, false);
        }
    }

    final class TikTokApp extends App {
        final Field search = new Field("Search TikTok");
        TikTokApp() {
            super("tiktok", "TikTok", "♪", 0x111111, "Media", "Opens TikTok in your browser");
            search.submit = () -> { if (!search.text.isBlank()) open("https://www.tiktok.com/search?q=" + enc(search.text.trim())); };
        }
        void draw(Graphics2D g, float dt) {
            title(g, "TikTok");
            g.setFont(font(14, false));
            int y = 130;
            for (String line : wrap(g, "TikTok does not offer a feed or search that can run inside this phone, so these buttons open the real TikTok in your web browser.", SW - 40)) {
                text(g, line, 20, y, 14, fg(), false);
                y += 20;
            }
            button(g, "Browse For You feed", 40, 240, SW - 80, 46, 0xFE2C55, () -> open("https://www.tiktok.com/foryou"));
            field(g, search, 40, 310, SW - 80);
            button(g, "Search in browser", 40, 358, SW - 80, 46, 0x333333, search.submit);
        }
    }

    // ------------------------------------------------------------------ chess

    /** Full chess rules. Squares 0..63 from a8; pieces: +white / -black, 1=P 2=N 3=B 4=R 5=Q 6=K. */
    static final class Chess {
        int[] b = new int[64];
        int turn = 1, castle = 15, ep = -1, halfmove;
        final Map<String, Integer> seen = new HashMap<>();

        Chess() {
            int[] back = {4, 2, 3, 5, 6, 3, 2, 4};
            for (int i = 0; i < 8; i++) { b[i] = -back[i]; b[8 + i] = -1; b[48 + i] = 1; b[56 + i] = back[i]; }
            seen.put(position(), 1);
        }
        Chess(Chess o) { b = o.b.clone(); turn = o.turn; castle = o.castle; ep = o.ep; halfmove = o.halfmove; }
        String position() { return Arrays.toString(b) + turn + "," + castle + "," + ep; }

        static final int[][] KNIGHT = {{1, 2}, {2, 1}, {2, -1}, {1, -2}, {-1, -2}, {-2, -1}, {-2, 1}, {-1, 2}},
                DIAG = {{1, 1}, {1, -1}, {-1, 1}, {-1, -1}}, LINE = {{1, 0}, {-1, 0}, {0, 1}, {0, -1}};

        private int at(int r, int f) { return r < 0 || r > 7 || f < 0 || f > 7 ? 99 : b[r * 8 + f]; }

        boolean attacked(int sq, int by) {
            int r = sq / 8, f = sq % 8;
            if (at(r + by, f - 1) == by || at(r + by, f + 1) == by) return true;
            for (int[] d : KNIGHT) if (at(r + d[0], f + d[1]) == 2 * by) return true;
            for (int[][] set : new int[][][]{DIAG, LINE})
                for (int[] d : set)
                    for (int i = 1; i < 8; i++) {
                        int p = at(r + d[0] * i, f + d[1] * i);
                        if (p == 0) continue;
                        if (p != 99 && (p == 5 * by || p == (set == DIAG ? 3 : 4) * by || (i == 1 && p == 6 * by))) return true;
                        break;
                    }
            return false;
        }
        boolean inCheck(int side) {
            for (int i = 0; i < 64; i++) if (b[i] == 6 * side) return attacked(i, -side);
            return false;
        }

        /** Move encoding: from | to<<6 | promotionPiece<<12 */
        List<Integer> moves() {
            List<Integer> out = new ArrayList<>(48);
            for (int s = 0; s < 64; s++) {
                int p = b[s] * turn;
                if (p <= 0) continue;
                int r = s / 8, f = s % 8;
                if (p == 1) {
                    int nr = r - turn;
                    if (at(nr, f) == 0) {
                        pawn(out, s, nr * 8 + f);
                        if (r == (turn == 1 ? 6 : 1) && at(r - 2 * turn, f) == 0) out.add(s | ((r - 2 * turn) * 8 + f) << 6);
                    }
                    for (int df : new int[]{-1, 1}) {
                        int t = at(nr, f + df);
                        if (t != 99 && (t * turn < 0 || nr * 8 + f + df == ep)) pawn(out, s, nr * 8 + f + df);
                    }
                    continue;
                }
                if (p == 2 || p == 6) {
                    int[][] dirs = p == 2 ? KNIGHT : new int[][]{{1, 1}, {1, -1}, {-1, 1}, {-1, -1}, {1, 0}, {-1, 0}, {0, 1}, {0, -1}};
                    for (int[] d : dirs) {
                        int t = at(r + d[0], f + d[1]);
                        if (t != 99 && t * turn <= 0) out.add(s | ((r + d[0]) * 8 + f + d[1]) << 6);
                    }
                }
                if (p >= 3 && p <= 5)
                    for (int[][] set : new int[][][]{DIAG, LINE}) {
                        if ((p == 3 && set == LINE) || (p == 4 && set == DIAG)) continue;
                        for (int[] d : set)
                            for (int i = 1; i < 8; i++) {
                                int t = at(r + d[0] * i, f + d[1] * i);
                                if (t == 99 || t * turn > 0) break;
                                out.add(s | ((r + d[0] * i) * 8 + f + d[1] * i) << 6);
                                if (t != 0) break;
                            }
                    }
                if (p == 6 && s == (turn == 1 ? 60 : 4) && !attacked(s, -turn)) {
                    int bit = turn == 1 ? 0 : 2;
                    if ((castle >> bit & 1) != 0 && b[s + 1] == 0 && b[s + 2] == 0 && b[s + 3] == 4 * turn && !attacked(s + 1, -turn)) out.add(s | (s + 2) << 6);
                    if ((castle >> bit & 2) != 0 && b[s - 1] == 0 && b[s - 2] == 0 && b[s - 3] == 0 && b[s - 4] == 4 * turn && !attacked(s - 1, -turn)) out.add(s | (s - 2) << 6);
                }
            }
            out.removeIf(m -> { Chess c = new Chess(this); c.apply(m); return c.inCheck(turn); });
            return out;
        }
        private void pawn(List<Integer> out, int from, int to) {
            if (to < 8 || to >= 56) for (int p = 5; p >= 2; p--) out.add(from | to << 6 | p << 12);
            else out.add(from | to << 6);
        }
        void apply(int m) {
            int from = m & 63, to = m >> 6 & 63, promo = m >> 12, p = b[from], type = Math.abs(p);
            halfmove = type == 1 || b[to] != 0 ? 0 : halfmove + 1;
            if (type == 1 && to == ep) b[to + 8 * turn] = 0;
            ep = type == 1 && Math.abs(to - from) == 16 ? (from + to) / 2 : -1;
            b[to] = promo != 0 ? promo * turn : p;
            b[from] = 0;
            if (type == 6 && to - from == 2) { b[from + 1] = b[from + 3]; b[from + 3] = 0; }
            if (type == 6 && from - to == 2) { b[from - 1] = b[from - 4]; b[from - 4] = 0; }
            for (int sq : new int[]{from, to})
                castle &= switch (sq) { case 60 -> ~3; case 63 -> ~1; case 56 -> ~2; case 4 -> ~12; case 7 -> ~4; case 0 -> ~8; default -> ~0; };
            turn = -turn;
        }
        void play(int m) { apply(m); seen.merge(position(), 1, Integer::sum); }
        /** Null while the game is running. */
        String result() {
            if (moves().isEmpty()) return inCheck(turn) ? (turn == 1 ? "Checkmate - Black wins" : "Checkmate - White wins") : "Draw by stalemate";
            if (halfmove >= 100) return "Draw by the 50-move rule";
            if (seen.getOrDefault(position(), 0) >= 3) return "Draw by repetition";
            int minors = 0;
            for (int p : b) { int t = Math.abs(p); if (t == 1 || t == 4 || t == 5) return null; if (t == 2 || t == 3) minors++; }
            return minors <= 1 ? "Draw - insufficient material" : null;
        }
        long perft(int depth) {
            if (depth == 0) return 1;
            long n = 0;
            for (int m : moves()) { Chess c = new Chess(this); c.apply(m); n += c.perft(depth - 1); }
            return n;
        }
        static final int[] VALUE = {0, 100, 320, 330, 500, 900, 0};
        int evaluate() {
            int s = 0;
            for (int i = 0; i < 64; i++) {
                int p = b[i], t = Math.abs(p);
                if (p == 0) continue;
                int centre = 6 - (Math.abs(2 * (i % 8) - 7) + Math.abs(2 * (i / 8) - 7)) / 2;
                int v = VALUE[t] + (t == 2 || t == 3 ? centre * 6 : 0);
                if (t == 1) v += (p > 0 ? 6 - i / 8 : i / 8 - 1) * 8 + centre * 2;
                s += p > 0 ? v : -v;
            }
            return s * turn;
        }
        int search(int depth, int alpha, int beta, long deadline) {
            if (depth == 0 || System.currentTimeMillis() > deadline) return evaluate();
            List<Integer> ms = moves();
            if (ms.isEmpty()) return inCheck(turn) ? -100000 - depth : 0;
            ms.sort(Comparator.comparingInt(m -> -VALUE[Math.abs(b[m >> 6 & 63])]));
            for (int m : ms) {
                Chess c = new Chess(this);
                c.apply(m);
                int v = -c.search(depth - 1, -beta, -alpha, deadline);
                if (v >= beta) return beta;
                alpha = Math.max(alpha, v);
            }
            return alpha;
        }
        int bestMove(int depth) {
            List<Integer> ms = moves();
            Collections.shuffle(ms);
            int best = ms.get(0), alpha = -1_000_000;
            long deadline = System.currentTimeMillis() + 4000;
            for (int m : ms) {
                Chess c = new Chess(this);
                c.apply(m);
                int v = -c.search(depth - 1, -1_000_000, -alpha, deadline);
                if (System.currentTimeMillis() > deadline) break;
                if (v > alpha) { alpha = v; best = m; }
            }
            return best;
        }
        static String square(int s) { return "" + (char) ('a' + s % 8) + (8 - s / 8); }
        String describe(int m) {
            int from = m & 63, to = m >> 6 & 63, t = Math.abs(b[from]);
            if (t == 6 && Math.abs(to - from) == 2) return to > from ? "O-O" : "O-O-O";
            return (t == 1 ? "" : "" + " PNBRQK".charAt(t)) + square(from) + (b[to] != 0 || (t == 1 && to == ep) ? "x" : "-") + square(to)
                    + (m >> 12 != 0 ? "=" + " PNBRQK".charAt(m >> 12) : "");
        }
    }

    final class ChessApp extends App {
        Chess game;
        int mode;                    // 0 vs computer, 1 same phone, 2 online
        int mySide = 1, selected = -1, minutes = 10, level = 2, round, promotion = 5;
        String opponent, over, invitedBy, invited;
        int inviteMinutes;
        final List<String> history = new ArrayList<>();
        final double[] clock = new double[2];
        boolean thinking;
        long lastTick;
        ChessApp() { super("chess", "Chess", "♞", 0x7B5B3A, "Games", "Computer, same-phone and online chess"); }

        void start(int mode, int side, String opp) {
            this.mode = mode; mySide = side; opponent = opp;
            game = new Chess();
            history.clear();
            selected = -1; over = null; thinking = false; round++;
            clock[0] = clock[1] = minutes * 60;
            lastTick = System.nanoTime();
        }
        void tickClock(double dt) {
            if (game == null || over != null) return;
            int i = game.turn == 1 ? 0 : 1;
            clock[i] -= dt;
            if (clock[i] <= 0) { clock[i] = 0; over = (i == 0 ? "Black" : "White") + " wins on time"; }
        }
        void onlineTick() {
            long now = System.nanoTime();
            if (mode == 2) tickClock((now - lastTick) / 1e9);
            lastTick = now;
        }
        void move(int m) {
            history.add(game.describe(m));
            game.play(m);
            selected = -1;
            over = game.result();
            if (over == null && mode == 0 && game.turn != mySide) think();
        }
        void think() {
            thinking = true;
            Chess copy = new Chess(game);
            int r = round, depth = level + 1;
            async(() -> copy.bestMove(depth), m -> { if (r == round && over == null) { thinking = false; move(m); } });
        }
        void send(String to, JsonObject data) {
            JsonObject m = PhoneCore.this.json("type", "game", "to", to);
            m.add("data", data);
            net.send(m);
        }
        void onNet(String from, JsonObject d) {
            switch (str(d, "action")) {
                case "invite" -> { invitedBy = from; inviteMinutes = clamp(d.get("minutes").getAsInt(), 1, 60); PhoneCore.this.notify("Chess", from + " invited you to play", "chess"); }
                case "accept" -> { if (from.equals(invited)) { invited = null; start(2, 1, from); PhoneCore.this.notify("Chess", from + " accepted. You are White.", "chess"); } }
                case "move" -> {
                    if (mode != 2 || game == null || over != null || !from.equals(opponent) || game.turn == mySide) return;
                    int m = d.get("move").getAsInt();
                    if (!game.moves().contains(m)) return;   // never trust the other side
                    clock[mySide == 1 ? 1 : 0] = d.get("clock").getAsDouble();
                    move(m);
                    PhoneCore.this.notify("Chess", from + " moved", "chess");
                }
                case "resign" -> { if (mode == 2 && from.equals(opponent) && over == null) over = from + " resigned"; }
                default -> { }
            }
        }
        void click(int sq) {
            if (over != null || thinking || (mode != 1 && game.turn != mySide)) return;
            for (int m : game.moves())
                if ((m & 63) == selected && (m >> 6 & 63) == sq && (m >> 12 == 0 || m >> 12 == promotion)) {
                    move(m);
                    if (mode == 2) {
                        JsonObject d = PhoneCore.this.json("action", "move");
                        d.addProperty("move", m);
                        d.addProperty("clock", clock[mySide == 1 ? 0 : 1]);
                        send(opponent, d);
                    }
                    return;
                }
            selected = game.b[sq] * game.turn > 0 ? sq : -1;
        }
        void draw(Graphics2D g, float dt) {
            title(g, "Chess");
            if (game == null) { drawMenu(g); return; }
            if (mode != 2) tickClock(dt);
            button(g, "Menu", SW - 82, 52, 68, 30, 0x8E8E93, () -> {
                if (mode == 2 && over == null) send(opponent, PhoneCore.this.json("action", "resign"));
                game = null; round++; mode = 0;
            });
            boolean flip = mode == 2 && mySide == -1;
            int size = 40, ox = (SW - 320) / 2, oy = 130;
            text(g, "Black " + time(clock[1]), ox, flip ? oy + 342 : oy - 10, 15, fg(), game.turn == -1);
            text(g, "White " + time(clock[0]), ox, flip ? oy - 10 : oy + 342, 15, fg(), game.turn == 1);
            List<Integer> legal = selected >= 0 ? game.moves() : List.of();
            for (int i = 0; i < 64; i++) {
                int sq = flip ? 63 - i : i, x = ox + (i % 8) * size, y = oy + (i / 8) * size;
                fill(g, sq == selected ? 0xF6F669 : (sq / 8 + sq % 8) % 2 == 0 ? 0xEEEED2 : 0x769656, x, y, size, size, 0);
                for (int m : legal) if ((m & 63) == selected && (m >> 6 & 63) == sq) { fill(g, 0x80000000, x + 14, y + 14, 12, 12, 12); break; }
                int p = game.b[sq];
                if (p != 0) {
                    String s = String.valueOf("♟♞♝♜♛♚".charAt(Math.abs(p) - 1));
                    center(g, s, x + 21, y + 32, 33, p > 0 ? 0x333333 : 0xBBBBBB, false);
                    center(g, s, x + 20, y + 31, 33, p > 0 ? 0xFFFFFF : 0x111111, false);
                }
                hit(x, y, size, size, () -> click(sq));
            }
            String status = over != null ? over : thinking ? "Computer is thinking…" : (game.turn == 1 ? "White" : "Black") + " to move" + (game.inCheck(game.turn) ? " - check!" : "");
            center(g, status, SW / 2, 500, 16, fg(), true);
            button(g, "Promote to " + " PNBRQ".charAt(promotion), 12, 515, 130, 30, 0x8E8E93, () -> promotion = promotion == 2 ? 5 : promotion - 1);
            if (mode != 2) button(g, "Restart", SW - 112, 515, 100, 30, 0x0A84FF, () -> start(mode, 1, null));
            int plies = history.size(), first = Math.max(0, (plies + 1) / 2 - 5);
            for (int n = first; n * 2 < plies; n++)
                text(g, (n + 1) + ".  " + history.get(n * 2) + (n * 2 + 1 < plies ? "    " + history.get(n * 2 + 1) : ""), 24, 575 + (n - first) * 20, 14, fg(), false);
        }
        void drawMenu(Graphics2D g) {
            button(g, "Clock: " + minutes + " min", 40, 100, 125, 32, 0x8E8E93, () -> minutes = minutes == 3 ? 5 : minutes == 5 ? 10 : minutes == 10 ? 30 : 3);
            button(g, "AI level: " + level, 175, 100, 125, 32, 0x8E8E93, () -> level = level % 3 + 1);
            button(g, "Play the computer", 40, 145, SW - 80, 44, 0x7B5B3A, () -> start(0, 1, null));
            button(g, "Two players, one phone", 40, 198, SW - 80, 44, 0x7B5B3A, () -> start(1, 1, null));
            int y = 270;
            if (invitedBy != null) {
                button(g, "Accept " + invitedBy + "'s game (" + inviteMinutes + " min)", 40, y, SW - 80, 44, 0x34C759, () -> {
                    send(invitedBy, PhoneCore.this.json("action", "accept"));
                    minutes = inviteMinutes;
                    start(2, -1, invitedBy);
                    invitedBy = null;
                });
                y += 60;
            }
            text(g, "Invite a contact", 18, y + 14, 16, fg(), true);
            y += 26;
            for (String c : contacts()) {
                row(g, y, 0, SH - 20, c, c.equals(invited) ? "Invite sent" : status(c), () -> {
                    invited = c;
                    JsonObject d = PhoneCore.this.json("action", "invite");
                    d.addProperty("minutes", minutes);
                    send(c, d);
                });
                y += 58;
            }
        }
    }

    // ------------------------------------------------------------------ endless runner

    static final class Runner {
        static final class Item { int lane, type; double z; Item(int l, int t, double z) { lane = l; type = t; this.z = z; } }
        // types: 0 coin, 1 low barrier (jump), 2 high barrier (slide), 3 train (change lane)
        final List<Item> items = new ArrayList<>();
        final Random random;
        int lane = 1, coins;
        double jump, slide, distance, untilSpawn = 10, speed = 14;
        boolean dead;
        Runner(long seed) { random = new Random(seed); }
        int score() { return (int) distance + coins * 10; }
        void left() { lane = Math.max(0, lane - 1); }
        void right() { lane = Math.min(2, lane + 1); }
        void jump() { if (jump <= 0) { jump = 0.7; slide = 0; } }
        void slide() { slide = 0.7; jump = 0; }
        void step(double dt) {
            if (dead) return;
            speed = Math.min(34, 14 + distance / 60);
            distance += speed * dt;
            jump -= dt;
            slide -= dt;
            if ((untilSpawn -= speed * dt) <= 0) {
                untilSpawn = 13;
                int blocked = random.nextInt(3), type = 1 + random.nextInt(3);
                items.add(new Item(blocked, type, 60));
                if (distance > 300 && random.nextBoolean()) items.add(new Item((blocked + 1) % 3, 1 + random.nextInt(2), 60));
                items.add(new Item((blocked + 2) % 3, 0, 60));
            }
            for (Iterator<Item> it = items.iterator(); it.hasNext(); ) {
                Item i = it.next();
                double before = i.z;
                i.z -= speed * dt;
                if (before > 0 && i.z <= 0 && i.lane == lane) {
                    if (i.type == 0) { coins++; it.remove(); continue; }
                    if (!(i.type == 1 && jump > 0) && !(i.type == 2 && slide > 0)) dead = true;
                }
                if (i.z < -4) it.remove();
            }
        }
    }

    final class RunnerGame extends App {
        Runner run;
        int sx, sy;
        boolean paused;
        RunnerGame() { super("runner", "Dash", "»", 0xFF9500, "Games", "Three-lane endless runner"); }
        @Override void opened() { paused = run != null; }
        void restart() { run = new Runner(System.nanoTime()); paused = false; }
        @Override void key(int c) {
            if (run == null || run.dead) { if (c == KEY_SPACE || c == KEY_ENTER) restart(); return; }
            paused = false;
            if (c == KEY_LEFT || c == 'A') run.left();
            if (c == KEY_RIGHT || c == 'D') run.right();
            if (c == KEY_UP || c == 'W' || c == KEY_SPACE) run.jump();
            if (c == KEY_DOWN || c == 'S') run.slide();
        }
        @Override void down(int x, int y) { sx = x; sy = y; }
        @Override boolean drag(int x, int y) { return true; }
        @Override void up(int x, int y) {
            int dx = x - sx, dy = y - sy;
            if (Math.max(Math.abs(dx), Math.abs(dy)) < 30 || sy > SH - 40) return;
            key(Math.abs(dx) > Math.abs(dy) ? (dx < 0 ? KEY_LEFT : KEY_RIGHT) : (dy < 0 ? KEY_UP : KEY_DOWN));
        }
        void draw(Graphics2D g, float dt) {
            fill(g, 0x7EC8E3, 0, 0, SW, SH, 0);
            fill(g, 0x5B8C3A, 0, 200, SW, SH - 200, 0);
            fill(g, 0x6B6B70, 0, 200, SW, 0, 0);
            g.setColor(color(0x6B6B70));
            g.fillPolygon(new int[]{140, 200, SW + 30, -30}, new int[]{200, 200, SH, SH}, 4);
            if (run != null) {
                if (!paused) run.step(dt);
                List<Runner.Item> far = new ArrayList<>(run.items);
                far.sort((a, b) -> Double.compare(b.z, a.z));
                for (Runner.Item i : far) {
                    double k = 8 / (8 + Math.max(i.z, -2));
                    int x = (int) (SW / 2 + (i.lane - 1) * 110 * k), y = (int) (200 + 400 * k), w = (int) (90 * k);
                    if (i.type == 0) fill(g, 0xFFD60A, x - w / 6, y - w / 2, w / 3, w / 3, w);
                    else if (i.type == 1) fill(g, 0xFF3B30, x - w / 2, y - w / 2, w, w / 2, 6);
                    else if (i.type == 2) { fill(g, 0xAF52DE, x - w / 2, y - w * 2, w, w, 6); fill(g, 0x333333, x - w / 2, y - w, 4, w, 0); fill(g, 0x333333, x + w / 2 - 4, y - w, 4, w, 0); }
                    else fill(g, 0x1D4E89, x - w / 2, y - w * 2, w, w * 2, 8);
                }
                int px = SW / 2 + (run.lane - 1) * 110, py = 600 - (int) (run.jump > 0 ? Math.sin(Math.PI * run.jump / 0.7) * 90 : 0);
                int h = run.slide > 0 ? 30 : 76;
                fill(g, 0x2B8C8C, px - 22, py - h, 44, h, 8);
                fill(g, 0xB88A69, px - 16, py - h - 30, 32, 30, 4);
                text(g, "Score " + run.score(), 20, 66, 20, 0x111111, true);
                text(g, "Coins " + run.coins, 20, 90, 15, 0x111111, false);
                if (run.dead) store.score("runner", run.score());
            }
            text(g, "Best " + store.score("runner", 0), SW - 110, 66, 15, 0x111111, true);
            if (run == null || run.dead || paused) {
                center(g, run == null ? "Dash" : run.dead ? "Crashed!" : "Paused", SW / 2, 300, 40, 0xFFFFFF, true);
                center(g, "Arrows / WASD or swipe", SW / 2, 335, 14, 0xFFFFFF, false);
                button(g, run == null ? "Play" : run.dead ? "Restart" : "Resume", SW / 2 - 60, 360, 120, 44, 0xFF9500, () -> { if (paused && !run.dead) paused = false; else restart(); });
            }
        }
    }

    // ------------------------------------------------------------------ block puzzle

    static final class Blocks {
        static final int[][][] SHAPES = {
                {{0, 0}}, {{0, 0}, {1, 0}}, {{0, 0}, {0, 1}}, {{0, 0}, {1, 0}, {2, 0}}, {{0, 0}, {0, 1}, {0, 2}},
                {{0, 0}, {1, 0}, {2, 0}, {3, 0}}, {{0, 0}, {0, 1}, {0, 2}, {0, 3}}, {{0, 0}, {1, 0}, {0, 1}, {1, 1}},
                {{0, 0}, {0, 1}, {1, 1}}, {{1, 0}, {0, 1}, {1, 1}}, {{0, 0}, {1, 0}, {0, 1}}, {{0, 0}, {1, 0}, {1, 1}},
                {{0, 0}, {1, 0}, {2, 0}, {1, 1}}, {{0, 0}, {0, 1}, {0, 2}, {1, 2}, {2, 2}},
                {{0, 0}, {1, 0}, {2, 0}, {0, 1}, {1, 1}, {2, 1}, {0, 2}, {1, 2}, {2, 2}}};
        final int[] grid = new int[64];
        final int[] tray = new int[3];   // shape index, -1 = used
        final Random random;
        int score;
        Blocks(long seed) { random = new Random(seed); deal(); }
        void deal() { for (int i = 0; i < 3; i++) tray[i] = random.nextInt(SHAPES.length); }
        boolean fits(int shape, int x, int y) {
            for (int[] c : SHAPES[shape]) {
                int cx = x + c[0], cy = y + c[1];
                if (cx < 0 || cy < 0 || cx > 7 || cy > 7 || grid[cy * 8 + cx] != 0) return false;
            }
            return true;
        }
        boolean place(int slot, int x, int y) {
            int s = tray[slot];
            if (s < 0 || !fits(s, x, y)) return false;
            for (int[] c : SHAPES[s]) grid[(y + c[1]) * 8 + x + c[0]] = 1 + s % 6;
            score += SHAPES[s].length;
            tray[slot] = -1;
            List<Integer> clear = new ArrayList<>();
            int lines = 0;
            for (int a = 0; a < 8; a++) {
                boolean row = true, col = true;
                for (int b = 0; b < 8; b++) { row &= grid[a * 8 + b] != 0; col &= grid[b * 8 + a] != 0; }
                if (row) { lines++; for (int b = 0; b < 8; b++) clear.add(a * 8 + b); }
                if (col) { lines++; for (int b = 0; b < 8; b++) clear.add(b * 8 + a); }
            }
            clear.forEach(i -> grid[i] = 0);
            score += lines * lines * 10;
            if (tray[0] < 0 && tray[1] < 0 && tray[2] < 0) deal();
            return true;
        }
        boolean over() {
            for (int s : tray)
                if (s >= 0) for (int i = 0; i < 64; i++) if (fits(s, i % 8, i / 8)) return false;
            return true;
        }
    }

    final class BlockGame extends App {
        static final int[] COLORS = {0, 0xFF3B30, 0xFF9500, 0xFFCC00, 0x34C759, 0x0A84FF, 0xAF52DE};
        Blocks game = new Blocks(System.nanoTime());
        int slot = -1, px, py;
        BlockGame() { super("blocks", "Blocks", "▦", 0x5856D6, "Games", "Place blocks, clear lines"); }
        @Override void down(int x, int y) {
            slot = y > 480 && y < 590 && !game.over() ? clamp((x - 5) / 110, 0, 2) : -1;
            px = x; py = y;
        }
        @Override boolean drag(int x, int y) { px = x; py = y; return true; }
        @Override void up(int x, int y) {
            if (slot >= 0 && game.tray[slot] >= 0) {
                int[] o = origin(game.tray[slot], x, y);
                if (game.place(slot, o[0], o[1])) store.score("blocks", game.score);
            }
            slot = -1;
        }
        // the dragged piece floats above the cursor so it stays visible
        int[] origin(int shape, int x, int y) {
            return new int[]{Math.round((x - 10 - width(shape) * 20) / 40f), Math.round((y - 60 - 110 - height(shape) * 20) / 40f)};
        }
        int width(int s) { return Arrays.stream(Blocks.SHAPES[s]).mapToInt(c -> c[0]).max().orElse(0) + 1; }
        int height(int s) { return Arrays.stream(Blocks.SHAPES[s]).mapToInt(c -> c[1]).max().orElse(0) + 1; }
        void draw(Graphics2D g, float dt) {
            title(g, "Blocks");
            text(g, "Score " + game.score + "   Best " + store.score("blocks", 0), 18, 100, 15, fg(), false);
            button(g, "Restart", SW - 96, 56, 82, 30, 0x5856D6, () -> game = new Blocks(System.nanoTime()));
            for (int i = 0; i < 64; i++) fill(g, game.grid[i] == 0 ? panel() : COLORS[game.grid[i]], 10 + (i % 8) * 40 + 1, 110 + (i / 8) * 40 + 1, 38, 38, 8);
            for (int s = 0; s < 3; s++) {
                int shape = game.tray[s];
                if (shape < 0 || s == slot) continue;
                for (int[] c : Blocks.SHAPES[shape]) fill(g, COLORS[1 + shape % 6], 60 + s * 110 - width(shape) * 10 + c[0] * 20, 535 - height(shape) * 10 + c[1] * 20, 19, 19, 5);
            }
            if (slot >= 0 && game.tray[slot] >= 0) {
                int shape = game.tray[slot];
                int[] o = origin(shape, px, py);
                if (game.fits(shape, o[0], o[1])) for (int[] c : Blocks.SHAPES[shape]) fill(g, 0x60888888, 10 + (o[0] + c[0]) * 40, 110 + (o[1] + c[1]) * 40, 40, 40, 8);
                for (int[] c : Blocks.SHAPES[shape]) fill(g, COLORS[1 + shape % 6], px - width(shape) * 20 + c[0] * 40, py - 60 - height(shape) * 20 + c[1] * 40, 38, 38, 8);
            }
            if (game.over()) {
                fill(g, 0xC0000000, 40, 220, SW - 80, 100, 24);
                center(g, "Game over", SW / 2, 280, 32, 0xFFFFFF, true);
            }
        }
    }

    // ------------------------------------------------------------------ AI, notes, store, settings

    final class AIApp extends App {
        final Field input = new Field("Ask anything");
        int current = -1;
        String request;
        boolean showList;
        AIApp() {
            super("ai", "Assistant", "✦", 0x10A37F, "Productivity", "AI chat through your MinePhone server");
            input.max = 2000;
            input.submit = this::send;
        }
        JsonArray chats() { return store.arr("aiChats"); }
        JsonArray chat() {
            if (current < 0 || current >= chats().size()) { chats().add(new JsonArray()); current = chats().size() - 1; }
            return chats().get(current).getAsJsonArray();
        }
        void send() {
            if (request != null) return;
            if (!net.online) { PhoneCore.this.notify("Assistant", "Connect to a MinePhone server first (Settings)", "settings"); return; }
            String q = input.take();
            if (q.isEmpty()) return;
            JsonArray c = chat();
            c.add(PhoneCore.this.json("role", "user", "content", q));
            JsonArray send = new JsonArray();
            for (int i = Math.max(0, c.size() - 19); i < c.size(); i++) send.add(c.get(i).deepCopy());
            c.add(PhoneCore.this.json("role", "assistant", "content", ""));
            request = UUID.randomUUID().toString();
            JsonObject m = PhoneCore.this.json("type", "ai", "id", request);
            m.add("messages", send);
            net.send(m);
            scroll = 0;
            store.dirty = true;
        }
        void onNet(JsonObject m) {
            if (request == null || !request.equals(str(m, "id"))) return;
            JsonArray c = chat();
            JsonObject answer = c.get(c.size() - 1).getAsJsonObject();
            if (str(m, "type").equals("ai_delta")) answer.addProperty("content", str(answer, "content") + str(m, "text"));
            else {
                if (!str(m, "error").isEmpty()) answer.addProperty("content", str(answer, "content") + "\n[" + str(m, "error") + "]");
                request = null;
            }
            store.dirty = true;
        }
        void stop() { if (request != null) { net.send("ai_stop", "id", request); request = null; } }
        void draw(Graphics2D g, float dt) {
            button(g, "History", 12, 50, 76, 30, 0x8E8E93, () -> { stop(); showList = !showList; scroll = 0; });
            button(g, "New chat", SW - 100, 50, 88, 30, 0x10A37F, () -> {
                stop();
                chats().add(new JsonArray());
                while (chats().size() > 30) chats().remove(0);
                current = chats().size() - 1;
                showList = false;
                scroll = 0;
            });
            if (showList) {
                maxScroll = Math.max(0, chats().size() * 58 - 560);
                int y = 96 - scroll;
                for (int i = chats().size() - 1; i >= 0; i--, y += 58) {
                    int n = i;
                    JsonArray c = chats().get(i).getAsJsonArray();
                    row(g, y, 90, SH - 20, c.size() == 0 ? "Empty chat" : str(c.get(0).getAsJsonObject(), "content"), null, () -> { current = n; showList = false; scroll = 0; });
                }
                return;
            }
            Graphics2D c = (Graphics2D) g.create();
            c.clipRect(0, 90, SW, SH - 160);
            c.setFont(font(14, false));
            JsonArray msgs = current >= 0 && current < chats().size() ? chats().get(current).getAsJsonArray() : new JsonArray();
            int y = SH - 80 + scroll, total = 0;
            for (int i = msgs.size() - 1; i >= 0; i--) {
                JsonObject m = msgs.get(i).getAsJsonObject();
                boolean mine = str(m, "role").equals("user");
                String body = str(m, "content");
                if (body.isEmpty()) body = request != null ? "Thinking" + ".".repeat((int) (System.currentTimeMillis() / 300 % 4)) : "[stopped]";
                c.setFont(font(14, false));
                List<String> lines = wrap(c, body, 270);
                int h = lines.size() * 18 + 14;
                y -= h + 8;
                total += h + 8;
                int x = mine ? SW - 306 : 12;
                if (y + h > 0 && y < SH) {
                    fill(c, mine ? 0x10A37F : panel(), x, y, 294, h, 20);
                    for (int k = 0; k < lines.size(); k++) text(c, lines.get(k), x + 12, y + 21 + k * 18, 14, mine ? 0xFFFFFF : fg(), false);
                }
            }
            c.dispose();
            maxScroll = Math.max(0, total - (SH - 180));
            field(g, input, 12, SH - 62, SW - 90);
            button(g, request == null ? "Send" : "Stop", SW - 70, SH - 60, 58, 32, request == null ? 0x10A37F : 0xFF3B30, request == null ? this::send : this::stop);
        }
        @Override void scrollBy(int dy) { super.scrollBy(showList ? dy : -dy); }
    }

    final class NotesApp extends App {
        final Field input = new Field("New note");
        NotesApp() {
            super("notes", "Notes", "✎", 0xE0A800, "Productivity", "Quick notes (coordinates, to-dos)");
            input.submit = () -> { String t = input.take(); if (!t.isEmpty()) store.log("notes", t); };
        }
        void draw(Graphics2D g, float dt) {
            title(g, "Notes");
            field(g, input, 12, 92, SW - 90);
            button(g, "Add", SW - 70, 94, 58, 32, 0xE0A800, input.submit);
            JsonArray a = store.arr("notes");
            maxScroll = Math.max(0, a.size() * 58 - 500);
            for (int i = a.size() - 1, y = 142 - scroll; i >= 0; i--, y += 58) {
                int n = i;
                row(g, y, 136, SH - 20, a.get(i).getAsString(), null, null);
                if (y >= 136 && y <= SH - 72) button(g, "Delete", SW - 82, y + 11, 62, 30, 0xFF3B30, () -> { a.remove(n); store.dirty = true; });
            }
        }
    }

    /** Apps are built into the mod. "Installing" shows one; nothing is ever downloaded or executed. */
    final class StoreApp extends App {
        final Field search = new Field("Search apps");
        int category;
        final String[] categories = {"All", "Games", "Media", "Productivity", "Installed"};
        StoreApp() { super("store", "App Store", "A", 0x0A84FF, "System", "Add and remove apps"); }
        void draw(Graphics2D g, float dt) {
            title(g, "App Store");
            field(g, search, 12, 90, SW - 24);
            button(g, "Category: " + categories[category], 12, 134, 180, 30, 0x8E8E93, () -> { category = (category + 1) % categories.length; scroll = 0; });
            int y = 174 - scroll, count = 0;
            String q = search.text.toLowerCase(Locale.ROOT);
            for (App a : apps.values()) {
                if (Store.SYSTEM.contains(a.id)) continue;
                if (!(a.name + " " + a.about).toLowerCase(Locale.ROOT).contains(q)) continue;
                boolean in = store.installed(a.id);
                if (category == 4 ? !in : category != 0 && !a.category.equals(categories[category])) continue;
                row(g, y, 170, SH - 20, a.name, a.about, null);
                if (y >= 170 && y <= SH - 72) {
                    boolean old = in && store.obj("installed").get(a.id).getAsInt() < a.version;
                    if (old) button(g, "Update", SW - 90, y + 11, 70, 30, 0x34C759, () -> store.install(a));
                    else button(g, in ? "Remove" : "Get", SW - 90, y + 11, 70, 30, in ? 0xFF3B30 : 0x0A84FF, () -> { if (in) uninstall(a); else store.install(a); });
                }
                y += 58;
                count++;
            }
            maxScroll = Math.max(0, count * 58 - (SH - 200));
        }
        void uninstall(App a) {
            if (a.id.equals("music")) music.stop();
            store.uninstall(a.id);
        }
    }

    final class SettingsApp extends App {
        final Field server = new Field("wss://your-server.example"), user = new Field("Username"), invite = new Field("Server invite code");
        SettingsApp() { super("settings", "Settings", "⚙", 0x636366, "System", "Phone preferences"); server.max = 200; user.max = 16; invite.max = 100; }
        @Override void opened() { server.text = store.str("server"); user.text = store.str("user"); invite.text = store.str("invite"); }
        void draw(Graphics2D g, float dt) {
            title(g, "Settings");
            button(g, dark() ? "Appearance: Dark" : "Appearance: Light", 12, 94, SW - 24, 36, 0x636366, () -> { store.root.addProperty("dark", !dark()); store.dirty = true; });
            text(g, "Wallpaper", 18, 160, 16, fg(), true);
            for (int i = 0; i < 4; i++) { int n = i; button(g, "Style " + (i + 1), 12 + i * 80, 170, 74, 32, new int[]{0x1E3C72, 0x2C7744, 0x8E2DE2, 0x414345}[i], () -> store.put("wallpaper", "g" + n)); }
            button(g, "Next custom image", 12, 210, SW - 24, 32, 0x0A84FF, this::nextWallpaper);
            text(g, "Put PNG/JPG files in config/minephone/wallpapers", 18, 260, 11, 0x888888, false);
            text(g, "MinePhone server", 18, 296, 16, fg(), true);
            field(g, server, 12, 306, SW - 24);
            field(g, user, 12, 348, SW - 24);
            field(g, invite, 12, 390, SW - 24);
            button(g, "Save and connect", 12, 436, 160, 36, 0x34C759, this::save);
            button(g, "Disconnect", 180, 436, SW - 192, 36, 0xFF3B30, () -> { store.put("server", ""); net.close(); });
            text(g, net.online ? "Connected" : net.state, 18, 498, 13, net.online ? 0x34C759 : 0x888888, false);
            g.setFont(font(12, false));
            int y = 530;
            for (String line : wrap(g, "Your messages, calls and AI chats pass through the server above. Only use a server run by someone you trust.", SW - 36)) { text(g, line, 18, y, 12, 0x888888, false); y += 17; }
            button(g, "Reset home screen layout", 12, 590, SW - 24, 32, 0x636366, () -> store.resetLayout(apps.values()));
        }
        void nextWallpaper() {
            try (var files = Files.list(dir.resolve("wallpapers"))) {
                List<String> names = files.map(p -> "file:" + p.getFileName()).filter(n -> n.toLowerCase(Locale.ROOT).matches(".*\\.(png|jpe?g)")).sorted().toList();
                if (names.isEmpty()) { PhoneCore.this.notify("Settings", "No images in the wallpapers folder", null); return; }
                images.keySet().removeIf(k -> k.startsWith("file:"));
                store.put("wallpaper", names.get((names.indexOf(store.str("wallpaper")) + 1) % names.size()));
            } catch (IOException e) { PhoneCore.this.notify("Settings", "Can't read wallpapers", null); }
        }
        void save() {
            String url = server.text.trim();
            if (!url.isEmpty() && !allowedServer(url)) { PhoneCore.this.notify("Settings", "Use a wss:// address (ws:// only for localhost)", null); return; }
            if (!user.text.matches("[A-Za-z0-9_]{3,16}")) { PhoneCore.this.notify("Settings", "Username: 3-16 letters, numbers or _", null); return; }
            net.close();
            // an account secret belongs to one server and name, and is never sent anywhere else
            store.put("server", url);
            store.put("user", user.text);
            store.put("invite", invite.text.trim());
            store.flush(true);
            if (!url.isEmpty()) net.connect();
        }
    }

    static boolean allowedServer(String url) {
        try {
            URI u = URI.create(url);
            if ("wss".equals(u.getScheme())) return u.getHost() != null;
            return "ws".equals(u.getScheme()) && ("localhost".equals(u.getHost()) || "127.0.0.1".equals(u.getHost()));
        } catch (IllegalArgumentException e) { return false; }
    }

    // ------------------------------------------------------------------ persistence

    static final class Store {
        static final Set<String> SYSTEM = Set.of("messages", "calls", "contacts", "settings", "store");
        final Path file;
        final Gson gson = new GsonBuilder().setPrettyPrinting().create();
        JsonObject root = new JsonObject();
        boolean dirty;
        private long lastSave;

        Store(Path file) {
            this.file = file;
            if (Files.exists(file)) {
                try { root = JsonParser.parseString(Files.readString(file)).getAsJsonObject(); }
                catch (Exception e) {
                    try { Files.move(file, file.resolveSibling("state.broken.json"), StandardCopyOption.REPLACE_EXISTING); }
                    catch (IOException ignored) { /* start fresh */ }
                }
            }
        }
        void initDefaults(Collection<? extends App> apps, String player) {
            def("user", new JsonPrimitive(player));
            def("server", new JsonPrimitive(""));
            def("invite", new JsonPrimitive(""));
            def("wallpaper", new JsonPrimitive("g0"));
            def("dark", new JsonPrimitive(true));
            for (String k : List.of("contacts", "messages", "groups", "calls", "recent", "notes", "aiChats")) def(k, new JsonArray());
            for (String k : List.of("playlists", "scores", "tokens")) def(k, new JsonObject());
            if (!root.has("installed")) {
                JsonObject in = new JsonObject();
                for (App a : apps) if (!a.id.equals("notes")) in.addProperty(a.id, a.version);
                root.add("installed", in);
            }
            if (!root.has("pages")) resetLayout(apps);
        }
        private void def(String k, JsonElement v) { if (!root.has(k)) root.add(k, v); }
        String str(String k) { return root.has(k) ? root.get(k).getAsString() : ""; }
        void put(String k, String v) { root.addProperty(k, v); dirty = true; }
        JsonArray arr(String k) { if (!root.has(k) || !root.get(k).isJsonArray()) root.add(k, new JsonArray()); return root.getAsJsonArray(k); }
        JsonObject obj(String k) { if (!root.has(k) || !root.get(k).isJsonObject()) root.add(k, new JsonObject()); return root.getAsJsonObject(k); }
        void log(String k, String v) { arr(k).add(v); while (arr(k).size() > 100) arr(k).remove(0); dirty = true; }
        int score(String game, int value) {
            int best = obj("scores").has(game) ? obj("scores").get(game).getAsInt() : 0;
            if (value > best) { obj("scores").addProperty(game, value); dirty = true; return value; }
            return best;
        }
        JsonArray json(List<Track> t) { return gson.toJsonTree(t).getAsJsonArray(); }
        List<Track> tracks(JsonArray a) {
            List<Track> out = new ArrayList<>();
            for (JsonElement e : a) out.add(gson.fromJson(e, Track.class));
            return out;
        }
        void recent(Track t) {
            JsonArray a = arr("recent");
            for (int i = a.size() - 1; i >= 0; i--) if (a.get(i).getAsJsonObject().get("source").getAsString().equals(t.source)) a.remove(i);
            JsonArray out = new JsonArray();
            out.add(gson.toJsonTree(t));
            for (int i = 0; i < Math.min(19, a.size()); i++) out.add(a.get(i));
            root.add("recent", out);
            dirty = true;
        }
        boolean installed(String id) { return SYSTEM.contains(id) || obj("installed").has(id); }

        // ---- home layout: pages of "appId" or "folder:Name:id,id"
        List<List<String>> pages() {
            List<List<String>> out = new ArrayList<>();
            for (JsonElement p : arr("pages")) {
                List<String> l = new ArrayList<>();
                p.getAsJsonArray().forEach(e -> l.add(e.getAsString()));
                out.add(l);
            }
            if (out.isEmpty()) out.add(new ArrayList<>());
            return out;
        }
        void setPages(List<List<String>> pages) {
            pages.removeIf(List::isEmpty);
            root.add("pages", gson.toJsonTree(pages));
            dirty = true;
        }
        void resetLayout(Collection<? extends App> apps) {
            List<List<String>> pages = new ArrayList<>();
            pages.add(new ArrayList<>(List.of("contacts", "ai", "youtube", "tiktok", "folder:Games:chess,runner,blocks", "store")));
            setPages(pages);
            if (installed("notes")) add("notes");
        }
        void add(String id) {
            List<List<String>> p = pages();
            if (p.get(p.size() - 1).size() >= 20) p.add(new ArrayList<>());
            p.get(p.size() - 1).add(id);
            setPages(p);
        }
        void install(App a) {
            boolean had = obj("installed").has(a.id);
            obj("installed").addProperty(a.id, a.version);
            if (!had && !a.id.equals("music")) add(a.id);
            dirty = true;
        }
        void uninstall(String id) {
            obj("installed").remove(id);
            List<List<String>> p = pages();
            for (List<String> page : p) {
                page.remove(id);
                for (int i = page.size() - 1; i >= 0; i--)
                    if (page.get(i).startsWith("folder:")) {
                        String f = without(page.get(i), id);
                        if (f == null) page.remove(i); else page.set(i, f);
                    }
            }
            setPages(p);
        }
        static String without(String folder, String id) {
            String[] p = folder.split(":", 3);
            List<String> ids = new ArrayList<>(Arrays.asList(p[2].split(",")));
            ids.remove(id);
            return ids.isEmpty() ? null : "folder:" + p[1] + ":" + String.join(",", ids);
        }
        void takeFromFolder(String folder, String id) {
            List<List<String>> p = pages();
            for (List<String> page : p) {
                int i = page.indexOf(folder);
                if (i < 0) continue;
                String f = without(folder, id);
                if (f == null) page.set(i, id);
                else { page.set(i, f); if (page.size() < 20) page.add(id); else p.add(new ArrayList<>(List.of(id))); }
                setPages(p);
                return;
            }
        }
        /** Move a home item: onto another icon makes a folder, an edge changes page. */
        void move(String item, int page, int target, int edge) {
            List<List<String>> p = pages();
            List<String> from = p.get(page);
            if (!from.contains(item)) return;
            if (edge != 0) {
                int to = page + edge;
                if (to < 0) return;
                if (to >= p.size()) p.add(new ArrayList<>());
                from.remove(item);
                p.get(to).add(item);
            } else if (target >= 0 && target < from.size() && !from.get(target).equals(item) && !item.startsWith("folder:")) {
                String other = from.get(target);
                from.set(target, other.startsWith("folder:") ? other + "," + item : "folder:Folder:" + other + "," + item);
                from.remove(item);
            } else {
                from.remove(item);
                from.add(clamp(target < 0 ? from.size() : target, 0, from.size()), item);
            }
            setPages(p);
        }
        void flush(boolean now) {
            if (!dirty || (!now && System.currentTimeMillis() - lastSave < 2000)) return;
            lastSave = System.currentTimeMillis();
            try {
                Path tmp = file.resolveSibling("state.tmp");
                Files.writeString(tmp, gson.toJson(root));
                Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
                dirty = false;
            } catch (IOException e) { System.err.println("[MinePhone] Could not save: " + e.getMessage()); }
        }
    }

    // ------------------------------------------------------------------ networking

    JsonObject json(String... kv) {
        JsonObject o = new JsonObject();
        for (int i = 0; i + 1 < kv.length; i += 2) o.addProperty(kv[i], kv[i + 1]);
        return o;
    }

    final class Net {
        volatile boolean online;
        String state = "Not connected";
        final Set<String> presence = new HashSet<>();
        private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
        private WebSocket socket;
        private CompletableFuture<?> chain = CompletableFuture.completedFuture(null);
        private int generation;

        /** Account secret for this server + username. Created on first use. */
        private String token(String key) {
            JsonObject tokens = store.obj("tokens");
            if (!tokens.has(key)) {
                byte[] b = new byte[32];
                new java.security.SecureRandom().nextBytes(b);
                tokens.addProperty(key, Base64.getEncoder().encodeToString(b));
                store.dirty = true;
                store.flush(true);
            }
            return tokens.get(key).getAsString();
        }

        void connect() {
            String url = store.str("server"), user = store.str("user");
            if (!allowedServer(url)) { state = "Invalid server address"; return; }
            final int gen = ++generation;
            state = "Connecting…";
            JsonObject hello = PhoneCore.this.json("type", "hello", "user", user, "token", token(url + "|" + user), "invite", store.str("invite"));
            http.newWebSocketBuilder().buildAsync(URI.create(url), new WebSocket.Listener() {
                final StringBuilder buffer = new StringBuilder();
                @Override public CompletionStage<?> onText(WebSocket ws, CharSequence data, boolean lastPart) {
                    buffer.append(data);
                    if (buffer.length() > 4_000_000) { ws.abort(); return null; }
                    if (lastPart) {
                        String s = buffer.toString();
                        buffer.setLength(0);
                        later(() -> receive(gen, s));
                    }
                    ws.request(1);
                    return null;
                }
                @Override public CompletionStage<?> onClose(WebSocket ws, int code, String reason) { later(() -> lost(gen, reason)); return null; }
                @Override public void onError(WebSocket ws, Throwable error) { later(() -> lost(gen, error.getMessage())); }
            }).whenComplete((ws, error) -> later(() -> {
                if (gen != generation) { if (ws != null) ws.abort(); return; }
                if (error != null) { lost(gen, "Could not reach server"); return; }
                socket = ws;
                chain = CompletableFuture.completedFuture(null);
                write(hello);
            }));
        }

        private void receive(int gen, String s) {
            if (gen != generation) return;
            JsonObject m = JsonParser.parseString(s).getAsJsonObject();
            if (str(m, "type").equals("welcome")) { online = true; presence.clear(); }
            if (str(m, "type").equals("fatal")) {   // bad credentials: do not retry
                generation++;
                drop();
                state = str(m, "text");
                PhoneCore.this.notify("MinePhone server", state, "settings");
                return;
            }
            onServer(m);
        }

        private void lost(int gen, String why) {
            if (gen != generation) return;
            drop();
            state = "Disconnected" + (why == null || why.isEmpty() ? "" : ": " + why) + " (retrying)";
            CompletableFuture.delayedExecutor(8, TimeUnit.SECONDS).execute(() -> later(() -> { if (gen == generation) connect(); }));
        }

        private void drop() {
            online = false;
            socket = null;
            endCall(false);
            ((AIApp) apps.get("ai")).request = null;
        }

        void close() {
            generation++;
            if (socket != null) socket.abort();
            drop();
            state = "Not connected";
        }

        private void write(JsonObject m) {
            WebSocket ws = socket;
            if (ws == null) return;
            String s = m.toString();
            chain = chain.handle((a, b) -> null).thenCompose(x -> ws.sendText(s, true));
        }
        synchronized void send(JsonObject m) { if (online) write(m); }
        void send(String type, String... kv) {
            JsonObject m = PhoneCore.this.json(kv);
            m.addProperty("type", type);
            send(m);
        }
    }

    // ------------------------------------------------------------------ voice: 8 kHz G.711 mu-law relayed by the server

    static byte toMuLaw(int s) {
        int sign = s < 0 ? 0x80 : 0;
        s = Math.min(Math.abs(s), 32635) + 132;
        int exp = 7;
        for (int mask = 0x4000; (s & mask) == 0 && exp > 0; mask >>= 1) exp--;
        return (byte) ~(sign | exp << 4 | (s >> (exp + 3)) & 15);
    }
    static short fromMuLaw(byte b) {
        int u = ~b & 255;
        int s = (((u & 15) << 3) + 132 << ((u >> 4) & 7)) - 132;
        return (short) ((u & 0x80) != 0 ? -s : s);
    }

    final class Voice {
        volatile boolean muted, active;
        volatile String problem;
        private final BlockingQueue<byte[]> incoming = new ArrayBlockingQueue<>(10);
        private int generation;
        private final AudioFormat format = new AudioFormat(8000, 16, 1, true, false);

        void start() {
            active = true;
            muted = false;
            problem = null;
            incoming.clear();
            int gen = ++generation;
            daemon(() -> capture(gen), "minephone-mic").start();
            daemon(() -> speaker(gen), "minephone-voice").start();
        }
        void stop() { active = false; generation++; }
        void play(byte[] ulaw) {
            if (ulaw.length > 4000) return;
            while (!incoming.offer(ulaw)) incoming.poll();   // drop old audio rather than lag
        }
        private void capture(int gen) {
            try (TargetDataLine mic = AudioSystem.getTargetDataLine(format)) {
                mic.open(format, 3200);
                mic.start();
                byte[] pcm = new byte[640];   // 40 ms
                while (gen == generation) {
                    int n = mic.read(pcm, 0, pcm.length);
                    if (muted || n < 2) continue;
                    byte[] out = new byte[n / 2];
                    for (int i = 0; i < out.length; i++) out[i] = toMuLaw((short) ((pcm[2 * i] & 255) | pcm[2 * i + 1] << 8));
                    JsonObject m = PhoneCore.this.json("type", "audio", "d", Base64.getEncoder().encodeToString(out));
                    later(() -> { if (gen == generation) net.send(m); });
                }
            } catch (Exception e) { problem = "Microphone unavailable"; }
        }
        private void speaker(int gen) {
            try (SourceDataLine line = AudioSystem.getSourceDataLine(format)) {
                line.open(format, 3200);
                line.start();
                while (gen == generation) {
                    byte[] u = incoming.poll(100, TimeUnit.MILLISECONDS);
                    if (u == null) continue;
                    byte[] pcm = new byte[u.length * 2];
                    for (int i = 0; i < u.length; i++) { short s = fromMuLaw(u[i]); pcm[2 * i] = (byte) s; pcm[2 * i + 1] = (byte) (s >> 8); }
                    line.write(pcm, 0, pcm.length);
                }
            } catch (Exception e) { problem = "Speaker unavailable"; }
        }
    }

    // ------------------------------------------------------------------ utilities

    static Thread daemon(Runnable r, String name) { Thread t = new Thread(r, name); t.setDaemon(true); return t; }
    static String str(JsonObject o, String k) { JsonElement e = o.get(k); return e == null || e.isJsonNull() ? "" : e.getAsString(); }
    static String clip(String s, int n) { return s.length() <= n ? s : s.substring(0, n); }
    static String enc(String s) { return URLEncoder.encode(s, StandardCharsets.UTF_8); }
    static int clamp(int v, int lo, int hi) { return Math.max(lo, Math.min(hi, v)); }
    static float clampF(float v, float lo, float hi) { return Math.max(lo, Math.min(hi, v)); }
    static float ease(float t) { return 1 - (1 - t) * (1 - t) * (1 - t); }
    static String time(double s) { return String.format("%d:%02d", (int) s / 60, (int) s % 60); }
    static String stamp(long ms) {
        return DateTimeFormatter.ofPattern("MMM d, h:mm a", Locale.US).format(Instant.ofEpochMilli(ms).atZone(ZoneId.systemDefault()));
    }
}
