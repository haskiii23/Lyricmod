package lyrics;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.phys.Vec3;

public class LyricsMod implements ModInitializer {
	private static final double SCALE = 3.0;     // розмір букв
	private static final double DISTANCE = 10;   // блоків перед гравцем
	private static final int KEEP = 4;           // скільки рядків лишати у світі
	private static final long OFFSET_MS = 200;   // плюс = текст раніше

	private static final Pattern LRC = Pattern.compile("^\\[(\\d+):(\\d+(?:\\.\\d+)?)\\](.*)$");
	private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();

	private record Line(long ms, String text) {}
	private record Playback(String title, String artist, long position, boolean playing, long readAt) {}

	private volatile Playback playback;
	private volatile List<Line> lines = List.of();
	private volatile String track = "";
	private volatile String notice;
	private Process monitor;
	private UUID owner;
	private int shown = -1;
	private int slot;

	@Override
	public void onInitialize() {
		CommandRegistrationCallback.EVENT.register((dispatcher, registryAccess, environment) ->
				dispatcher.register(Commands.literal("lyrics")
						.then(Commands.literal("start").executes(c -> start(c.getSource())))
						.then(Commands.literal("stop").executes(c -> stop(c.getSource().getServer())))));
		ServerTickEvents.END_SERVER_TICK.register(this::tick);
		ServerLifecycleEvents.SERVER_STOPPING.register(this::stop);
		// Автозапуск, щойно гравець заходить у світ
		ServerPlayConnectionEvents.JOIN.register((handler, sender, server) -> server.execute(() -> {
			if (owner == null) start(handler.getPlayer().createCommandSourceStack());
		}));
		ServerPlayConnectionEvents.DISCONNECT.register((handler, server) -> server.execute(() -> {
			if (handler.getPlayer().getUUID().equals(owner)) stop(server);
		}));
	}

	private int start(CommandSourceStack source) {
		ServerPlayer player = source.getPlayer();
		if (player == null) return 0;
		stop(source.getServer());
		try {
			Path script = FabricLoader.getInstance().getConfigDir().resolve("lyricsworld.ps1");
			try (var in = LyricsMod.class.getResourceAsStream("/spotify.ps1")) {
				Files.write(script, in.readAllBytes());
			}
			monitor = new ProcessBuilder("powershell.exe", "-NoProfile", "-ExecutionPolicy", "Bypass",
					"-File", script.toString(), Long.toString(ProcessHandle.current().pid()))
					.redirectErrorStream(true).start();
		} catch (IOException e) {
			player.sendSystemMessage(Component.literal("Не запустився PowerShell: " + e.getMessage()));
			return 0;
		}
		owner = player.getUUID();
		Process process = monitor;
		Thread thread = new Thread(() -> read(process), "lyrics-spotify");
		thread.setDaemon(true);
		thread.start();
		player.sendSystemMessage(Component.literal("Слухаю Spotify..."));
		return 1;
	}

	private int stop(MinecraftServer server) {
		if (monitor != null) monitor.destroy();
		monitor = null;
		playback = null;
		lines = List.of();
		track = "";
		notice = null;
		owner = null;
		shown = -1;
		for (int i = 0; i < KEEP; i++) kill(server, i);
		return 1;
	}

	// Читає рядки виду: PLAY <таб> назва <таб> артист <таб> позиція <таб> стан
	private void read(Process process) {
		try (var out = new BufferedReader(new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
			String row;
			while ((row = out.readLine()) != null && process == monitor) {
				String[] p = row.split("\t");
				if (p.length != 5 || !p[0].equals("PLAY")) {
					System.out.println("[lyricsworld] " + row);
					continue;
				}
				playback = new Playback(p[1], p[2], Long.parseLong(p[3]), p[4].equals("1"), System.currentTimeMillis());
				String id = p[2] + " - " + p[1];
				if (!id.equals(track)) {
					track = id;
					lines = List.of();
					notice = "♪ " + id;
					CompletableFuture.runAsync(() -> load(id, p[1], p[2]));
				}
			}
		} catch (IOException | NumberFormatException e) {
			notice = "Помилка читання Spotify: " + e.getMessage();
		}
	}

	private void load(String id, String title, String artist) {
		try {
			String query = "track_name=" + URLEncoder.encode(title, StandardCharsets.UTF_8)
					+ "&artist_name=" + URLEncoder.encode(artist, StandardCharsets.UTF_8);
			HttpRequest request = HttpRequest.newBuilder(URI.create("https://lrclib.net/api/search?" + query))
					.header("User-Agent", "LyricsWorld/1.0 (Minecraft mod)")
					.timeout(Duration.ofSeconds(20)).build();
			HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
			List<Line> found = new ArrayList<>();
			for (JsonElement item : JsonParser.parseString(response.body()).getAsJsonArray()) {
				JsonObject object = item.getAsJsonObject();
				JsonElement synced = object.get("syncedLyrics");
				if (synced == null || synced.isJsonNull()) continue;
				for (String row : synced.getAsString().split("\n")) {
					Matcher m = LRC.matcher(row.trim());
					if (m.matches()) {
						long ms = (long) ((Integer.parseInt(m.group(1)) * 60 + Double.parseDouble(m.group(2))) * 1000);
						found.add(new Line(ms, m.group(3).trim()));
					}
				}
				if (!found.isEmpty()) break;
			}
			if (!id.equals(track)) return;
			lines = found;
			if (found.isEmpty()) notice = "Для цієї пісні немає синхронного тексту";
		} catch (Exception e) {
			if (id.equals(track)) notice = "Не вдалося завантажити текст: " + e.getMessage();
		}
	}

	private String lastTrack = "";

	private void tick(MinecraftServer server) {
		if (owner == null) return;
		ServerPlayer player = server.getPlayerList().getPlayer(owner);
		if (player == null) return;
		String message = notice;
		if (message != null) {
			notice = null;
			player.sendSystemMessage(Component.literal(message));
		}
		if (!track.equals(lastTrack)) {
			lastTrack = track;
			shown = -1;
		}
		Playback now = playback;
		List<Line> current = lines;
		if (now == null || !now.playing() || current.isEmpty()) return;
		long position = now.position() + System.currentTimeMillis() - now.readAt() + OFFSET_MS;
		int index = -1;
		while (index + 1 < current.size() && current.get(index + 1).ms() <= position) index++;
		if (index == shown) return;
		shown = index;
		if (index >= 0 && !current.get(index).text().isEmpty()) {
			place(server, player.createCommandSourceStack(), current.get(index).text());
		}
	}

	private void run(MinecraftServer server, ServerLevel level, String command) {
		CommandSourceStack source = server.createCommandSourceStack().withSuppressedOutput();
		if (level != null) source = source.withLevel(level);
		server.getCommands().performPrefixedCommand(source, command);
	}

	private void kill(MinecraftServer server, int number) {
		run(server, null, "kill @e[type=minecraft:text_display,tag=lw" + number + "]");
	}

	// Кожне слово стає окремо, на висоті землі під ним
	private void place(MinecraftServer server, CommandSourceStack view, String line) {
		ServerLevel level = view.getLevel();
		Vec3 origin = view.getPosition();
		float yaw = view.getRotation().y;
		double rad = Math.toRadians(yaw);
		double forwardX = -Math.sin(rad), forwardZ = Math.cos(rad);
		double rightX = -Math.cos(rad), rightZ = -Math.sin(rad);
		double charWidth = 6 * 0.025 * SCALE;

		slot = (slot + 1) % KEEP;
		kill(server, slot);
		String[] words = line.split("\\s+");
		double width = -charWidth;
		for (String word : words) width += (word.length() + 1) * charWidth;
		double offset = -width / 2;

		for (String word : words) {
			double middle = offset + word.length() * charWidth / 2;
			offset += (word.length() + 1) * charWidth;
			double x = origin.x + forwardX * DISTANCE + rightX * middle;
			double z = origin.z + forwardZ * DISTANCE + rightZ * middle;
			BlockPos column = BlockPos.containing(x, 0, z);
			if (!level.hasChunk(column.getX() >> 4, column.getZ() >> 4)) continue;
			double y = level.getHeightmapPos(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, column).getY() + 1.0;
			String escaped = word.replace("\\", "\\\\").replace("\"", "\\\"");
			run(server, level, String.format(Locale.ROOT,
					"summon minecraft:text_display %.3f %.3f %.3f {Tags:[\"lw%d\"],Rotation:[%.1ff,0f],"
							+ "text:{text:\"%s\"},billboard:\"fixed\",background:0,shadow:1b,line_width:2000,"
							+ "brightness:{sky:15,block:15},view_range:4f,"
							+ "transformation:{translation:[0f,0f,0f],left_rotation:[0f,0f,0f,1f],"
							+ "scale:[%.2ff,%.2ff,%.2ff],right_rotation:[0f,0f,0f,1f]}}",
					x, y, z, slot, yaw + 180f, escaped, SCALE, SCALE, SCALE));
		}
	}
}
