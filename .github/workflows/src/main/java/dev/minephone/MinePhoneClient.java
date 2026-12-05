package dev.minephone;

import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientLifecycleEvents;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keybinding.v1.KeyBindingHelper;
import net.fabricmc.fabric.api.client.rendering.v1.hud.HudElementRegistry;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.gl.RenderPipelines;
import net.minecraft.client.gui.Click;
import net.minecraft.client.gui.DrawContext;
import net.minecraft.client.gui.screen.Screen;
import net.minecraft.client.input.CharInput;
import net.minecraft.client.input.KeyInput;
import net.minecraft.client.option.KeyBinding;
import net.minecraft.client.texture.NativeImageBackedTexture;
import net.minecraft.text.Text;
import net.minecraft.util.Identifier;
import net.minecraft.util.Util;
import org.lwjgl.glfw.GLFW;
import org.lwjgl.stb.STBVorbis;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.libc.LibCStdlib;

import javax.sound.sampled.AudioFormat;
import javax.sound.sampled.AudioInputStream;
import java.awt.AlphaComposite;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.net.URI;
import java.nio.IntBuffer;
import java.nio.ShortBuffer;
import java.nio.file.Path;

/** Connects PhoneCore to Minecraft. Client only: nothing is sent to the Minecraft server. */
public final class MinePhoneClient implements ClientModInitializer {
    private static PhoneCore phone;
    private static KeyBinding openKey;

    @Override
    public void onInitializeClient() {
        openKey = KeyBindingHelper.registerKeyBinding(new KeyBinding("key.minephone.open", GLFW.GLFW_KEY_P,
                KeyBinding.Category.create(Identifier.of("minephone", "main"))));

        ClientTickEvents.END_CLIENT_TICK.register(client -> {
            if (phone == null) phone = new PhoneCore(FabricLoader.getInstance().getConfigDir().resolve("minephone"), host(client));
            phone.tick();
            while (openKey.wasPressed()) if (client.currentScreen == null && client.player != null) client.setScreen(new PhoneScreen());
        });
        ClientLifecycleEvents.CLIENT_STOPPING.register(client -> { if (phone != null) phone.shutdown(); });

        // calls and notifications while the phone is put away
        HudElementRegistry.addLast(Identifier.of("minephone", "hud"), (context, tickCounter) -> {
            MinecraftClient client = MinecraftClient.getInstance();
            String line = phone == null || client.currentScreen instanceof PhoneScreen ? null : phone.hudText();
            if (line != null) context.drawTextWithShadow(client.textRenderer, "[MinePhone] " + line, 6, 6, 0xFFFFFFFF);
        });
    }

    private static PhoneCore.Host host(MinecraftClient client) {
        return new PhoneCore.Host() {
            @Override public String playerName() { return client.getSession().getUsername(); }
            @Override public String clipboard() { return client.keyboard.getClipboard(); }
            @Override public void openUrl(String url) { Util.getOperatingSystem().open(URI.create(url)); }
            @Override public void closePhone() { client.setScreen(null); }
            @Override public AudioInputStream decodeOgg(Path file) { return decode(file); }
        };
    }

    /** OGG Vorbis through the stb library Minecraft already ships. Called on the music thread. */
    private static AudioInputStream decode(Path file) {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            IntBuffer channels = stack.mallocInt(1), rate = stack.mallocInt(1);
            ShortBuffer samples = STBVorbis.stb_vorbis_decode_filename(file.toString(), channels, rate);
            if (samples == null) return null;
            try {
                byte[] pcm = new byte[samples.remaining() * 2];
                for (int i = 0; i < pcm.length / 2; i++) {
                    short s = samples.get(i);
                    pcm[2 * i] = (byte) s;
                    pcm[2 * i + 1] = (byte) (s >> 8);
                }
                AudioFormat format = new AudioFormat(rate.get(0), 16, channels.get(0), true, false);
                return new AudioInputStream(new ByteArrayInputStream(pcm), format, pcm.length / format.getFrameSize());
            } finally {
                LibCStdlib.free(samples);
            }
        }
    }

    /** Draws the phone into an image at the monitor's real resolution and shows it as one texture. */
    private static final class PhoneScreen extends Screen {
        private static final Identifier TEXTURE = Identifier.of("minephone", "phone");
        private NativeImageBackedTexture texture;
        private BufferedImage image;
        private int left, top, drawWidth, drawHeight;
        private long lastFrame;

        PhoneScreen() {
            super(Text.literal("MinePhone"));
            phone.onOpen();
        }

        @Override public boolean shouldPause() { return false; }
        @Override public void renderBackground(DrawContext context, int mouseX, int mouseY, float delta) {}

        @Override
        public void render(DrawContext context, int mouseX, int mouseY, float delta) {
            drawHeight = Math.max(1, height - 8);
            drawWidth = drawHeight * PhoneCore.W / PhoneCore.H;
            left = width - drawWidth - Math.max(8, width / 12);
            top = height - drawHeight;
            int scale = client.getWindow().getScaleFactor();
            int pixelWidth = drawWidth * scale, pixelHeight = drawHeight * scale;
            if (image == null || image.getWidth() != pixelWidth || image.getHeight() != pixelHeight) {
                release();
                image = new BufferedImage(pixelWidth, pixelHeight, BufferedImage.TYPE_INT_ARGB);
                texture = new NativeImageBackedTexture("minephone", pixelWidth, pixelHeight, false);
                client.getTextureManager().registerTexture(TEXTURE, texture);
                lastFrame = 0;
            }
            if (System.nanoTime() - lastFrame > 30_000_000L) {   // about 30 phone frames per second
                lastFrame = System.nanoTime();
                paint();
            }
            context.drawTexture(RenderPipelines.GUI_TEXTURED, TEXTURE, left, top, 0, 0,
                    drawWidth, drawHeight, pixelWidth, pixelHeight, pixelWidth, pixelHeight);
        }

        private void paint() {
            Graphics2D g = image.createGraphics();
            g.setComposite(AlphaComposite.Clear);
            g.fillRect(0, 0, image.getWidth(), image.getHeight());
            g.setComposite(AlphaComposite.SrcOver);
            g.scale(image.getWidth() / (double) PhoneCore.W, image.getHeight() / (double) PhoneCore.H);
            phone.render(g);
            g.dispose();
            int w = image.getWidth(), h = image.getHeight();
            int[] pixels = image.getRGB(0, 0, w, h, null, 0, w);
            for (int y = 0; y < h; y++)
                for (int x = 0; x < w; x++) texture.getImage().setColorArgb(x, y, pixels[y * w + x]);
            texture.upload();
        }

        private double phoneX(double x) { return (x - left) * PhoneCore.W / drawWidth; }
        private double phoneY(double y) { return (y - top) * PhoneCore.H / drawHeight; }
        private double lastX, lastY;

        @Override public void mouseMoved(double x, double y) { lastX = x; lastY = y; }

        // Pointer position is read straight from the mouse so it is current during drags.
        private void pointer() {
            lastX = client.mouse.getScaledX(client.getWindow());
            lastY = client.mouse.getScaledY(client.getWindow());
        }

        @Override public boolean mouseClicked(Click click, boolean doubled) {
            if (click.button() != 0) return false;
            pointer();
            phone.mouseDown(phoneX(lastX), phoneY(lastY));
            return true;
        }
        @Override public boolean mouseDragged(Click click, double offsetX, double offsetY) {
            pointer();
            phone.mouseDrag(phoneX(lastX), phoneY(lastY));
            return true;
        }
        @Override public boolean mouseReleased(Click click) {
            if (click.button() != 0) return false;
            pointer();
            phone.mouseUp(phoneX(lastX), phoneY(lastY));
            return true;
        }
        @Override public boolean mouseScrolled(double x, double y, double horizontal, double vertical) {
            phone.scroll(vertical);
            return true;
        }

        @Override public boolean keyPressed(KeyInput input) {
            if (input.isEscape() || (!phone.typing() && openKey.matchesKey(input))) close();
            else if (input.isPaste()) phone.paste();
            else phone.key(input.getKeycode());
            return true;
        }
        @Override public boolean charTyped(CharInput input) {
            if (input.isValidChar()) phone.typed(input.asString());
            return true;
        }

        private void release() {
            if (texture != null) client.getTextureManager().destroyTexture(TEXTURE);
            texture = null;
            image = null;
        }

        @Override public void removed() {
            phone.onClose();
            release();
        }
    }
}
