package net.discordjug.javabot.native_image;

import java.awt.Color;
import java.awt.image.BufferedImage;
import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import javax.imageio.ImageIO;

import net.discordjug.javabot.systems.user_commands.leaderboard.LeaderboardCreator;
import net.discordjug.javabot.util.Pair;
import net.discordjug.javabot.util.Plotter;

/**
 * Runs image generation logic to allow extracting GraalVM reachability metadata.
 * This class can be run with GraalVM using the following JVM argument:
 * {@code -agentlib:native-image-agent=config-output-dir=src/main/resources/META-INF/native-image/net.discordjug/javabot_agent}
 * 
 * Only metadata files generated on Linux are supported.
 */
class NativeImageHintsGenerationMain {
	
	public static void main(String[] args) throws IOException {
		createPlotWithPlotter();
		createLeaderboard();
	}

	private static void createPlotWithPlotter() throws IOException {
		List<Pair<String, Plotter.Bar>> data = List.of(new Pair<>("msg", new Plotter.Bar(List.of(new Pair<>(Color.RED, 1.)))));
		BufferedImage generatedImage = new Plotter(data, "General helper statistics","subtitle", false).plot();
		try (OutputStream os = new BufferedOutputStream(Files.newOutputStream(Path.of("target/img.png")))) {
			ImageIO.write(generatedImage, "png", os);
		}
	}
	
	private static void createLeaderboard() throws IOException {
		try (LeaderboardCreator creator = new LeaderboardCreator(3, "QuestionOfTheWeekHeader")) {
			creator.drawLeaderboardEntry(null, "a", 10, 1);
			creator.drawLeaderboardEntry(null, "a", 5, 2);
			creator.drawLeaderboardEntry(null, "a", 3, 3);
			creator.drawLeaderboardEntry(null, "a", 2, 4);
			byte[] bytes = creator.getImageBytes("testcache", "test");
			Files.write(Path.of("target/lead.png"), bytes);
		}
	}
}
