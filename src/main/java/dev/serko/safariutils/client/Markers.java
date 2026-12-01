package dev.serko.safariutils.client;

import dev.serko.safariutils.data.Critter;
import dev.serko.safariutils.data.SafariBiome;
import dev.serko.safariutils.session.SafariSession;
import dev.serko.safariutils.session.SessionManager;
import net.minecraft.core.BlockPos;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayList;
import java.util.List;

/** The positions worth highlighting, each behind its own setting. */
public final class Markers {
	private static final int LEARNED_CANDIDATE_COLOUR = 0xFFFF6B1A;

	/** How a marker is drawn. */
	public enum Style {
		/** Through the terrain, with its name and distance floating above it. */
		WAYPOINT,
		/** Depth-tested and unnamed: a box on the thing, seen only when the thing is. */
		HIGHLIGHT
	}

	/** A labeled box to render. Only waypoint boxes can ignore depth. */
	public record Marker(AABB box, String label, int colour, Style style,
			boolean seeThrough, boolean researchCandidate, boolean critterLabel, RecatchSpots.ActivePin pin) {
        public Marker(AABB box, String label, int colour, Style style, boolean seeThrough,
                boolean researchCandidate, boolean critterLabel) {
            this(box, label, colour, style, seeThrough, researchCandidate, critterLabel, null);
        }
        public Marker forFrame(float partialTick) {
            if (pin == null || !pin.followsBody()) return this;
            return new Marker(pin.frameBox(partialTick), label, colour, style, seeThrough, researchCandidate, critterLabel, pin);
        }
		public Marker(AABB box, String label, int colour, Style style, boolean seeThrough,
				boolean researchCandidate) {
			this(box, label, colour, style, seeThrough, researchCandidate, false);
		}

		public Marker(AABB box, String label, int colour, Style style, boolean seeThrough) {
			this(box, label, colour, style, seeThrough, false, false);
		}

		public Marker(AABB box, String label, int colour, Style style) {
			this(box, label, colour, style, true, false, false);
		}
	}

	private record GemPedestal(int placedBit, Marker marker) { }
	private static final List<GemPedestal> GEM_PEDESTALS = GemPedestals.ALL.stream()
		.map(pedestal -> new GemPedestal(pedestal.bit(), new Marker(new AABB(pedestal.base()),
			pedestal.label(), pedestal.colour(), Style.WAYPOINT))).toList();

	static void addGemPedestals(List<Marker> markers, int placedMask) {
		for (GemPedestal pedestal : GEM_PEDESTALS) {
			if ((placedMask & pedestal.placedBit()) == 0) markers.add(pedestal.marker());
		}
	}

	private Markers() {
	}

	/** MarkerRegistry is the sole cache owner and supplies matching recatch ownership. */
	static List<Marker> collect(List<RecatchSpots.ActivePin> recatchPins) {
		net.minecraft.client.Minecraft client = net.minecraft.client.Minecraft.getInstance();
		List<Marker> markers = new ArrayList<>();
		if (SessionManager.current() == null) {
			addLearnedCandidates(markers);
			return markers;
		}
		SafariConfig.DisplayConfig display = ConfigManager.get().display;
		SafariBiome biome = SafariLocation.biome();
		SafariSession session = SessionManager.current();
        LitterbugTimers.addMarkers(markers);

		if (biome == SafariBiome.CAVERN && SparklingMode.showGemPedestals()) {
			addGemPedestals(markers, SafariObjectives.placedGemMask()
				| dev.serko.safariutils.api.PartyItemSyncProviders.confirmedGemPlacements());
		}

		// Each objective is only marked in its own biome.
		if (display.highlightSnooperWalls) {
			addWalls(markers, WallTracker.SNOOPER, biome,
				Colours.argb(display.snooperWallColour, 0xFFFFAA00));
		}
		if (display.highlightTroodonWalls) {
			addWalls(markers, WallTracker.TROODON, biome,
				Colours.argb(display.troodonWallColour, 0xFF55AAFF));
		}

		if (display.highlightNests && biome == SafariBiome.FOREST
			&& !SparklingMode.hideNests(session)) {
			List<NestTracker.Nest> allNests = NestTracker.nests();
			int shown = 0;
			for (NestTracker.Nest nest : allNests) {
				if (!nest.unpunched()) continue;
				// Safe Mode deliberately shows every learned candidate. It removes an
				// empty one only after that block is visibly checked by NestTracker.
				boolean possible = SafeMode.nests() && !NestTracker.isConfirmedVisible(nest.pos());
				if (possible && display.hidePossibleWaypoints) continue;
				boolean seeThrough = true;
				String label = possible
					? "Nest (Possible)" : "Nest";
				markers.add(new Marker(new AABB(nest.pos()), label,
					Colours.argb(display.nestColour, 0xFF55FF55), Style.WAYPOINT, seeThrough));
				if (seeThrough) shown++;
			}
			logRenderDiagnostic("NEST", allNests.size(), shown, biome, SafeMode.nests());
		}

		if (display.highlightMounds && biome == SafariBiome.CAVERN
			&& !SparklingMode.hideMounds(session)) {
			for (BlockPos pos : MoundSpotter.mounds()) {
				boolean possible = SafeMode.mounds() && !MoundSpotter.isConfirmedVisible(pos);
				if (possible && display.hidePossibleWaypoints) continue;
				String label = possible
					? "Mound (Possible)" : "Mound (" + MoundSpotter.hits(pos) + "/5)";
				markers.add(block(moundDisplayPos(client, pos), label,
					Colours.argb(display.moundColour, 0xFFCC7744)));
			}
		}

		// Not gated on the biome: each is pinned by a capsule you threw, so it is
		// wherever you were standing when you threw it. Every active pin is drawn, not
		// just one — several can be open at once when more than one capsule is out.
		if (display.recatchHelper) {
			for (RecatchSpots.ActivePin pin : recatchPins) {
                if (!CritterMarkerGeometry.visibleInBiome(pin.critter(), pin.sparkling(), biome)) continue;
				if (!pin.sparkling() && SparklingMode.hideOrdinarySpecies(pin.critter(), session)) continue;
				int colour = display.recatchRarityColour
					? WaypointRenderer.critterHitboxColour(pin.critter(), pin.sparkling())
					: Colours.argb(display.recatchColour, 0xFFFFFF55);
				String label = (pin.sparkling() ? "SPARKLING " : "") + pin.critter().name()
					+ pityLabel(pin.critter(), pin.entityId());
				markers.add(new Marker(pin.box(), label, colour, Style.WAYPOINT,
					true, false, true, pin));
			}
		}

		// Filtered inside FloorDrops.positions() itself now, by the biome each
		// position was actually detected in — recorded once, reliably, at that
		// moment. An earlier version filtered here instead, with a fresh
		// per-position SafariAreaMap lookup that disagreed with the player's own
		// resolved biome often enough that drops stopped rendering even when
		// freshly confirmed and directly on screen.
		if ((display.floorDropLoot || display.floorDropQuestItems) && biome != null) {
			List<BlockPos> drops = FloorDrops.positions(biome);
			int shown = 0;
			for (BlockPos pos : drops) {
				// Candidate locations are safe to reveal; whether this run actually
				// spawned one remains unknown until the player can see the block.
				boolean possible = SafeMode.floorDrops() && !FloorDrops.isConfirmedVisible(pos);
				if (possible && display.hidePossibleWaypoints) continue;
				boolean seeThrough = true;
				FloorDropPattern.Kind kind = possible ? FloorDropPattern.Kind.UNKNOWN : FloorDrops.content(pos);
                if (!FloorDrops.markerEnabled(kind) || SparklingMode.hideFloorDrop(biome, session, kind)) continue;
                String label = possible ? "Floor Drop (Possible)" : kind.title;
                int colour = display.floorDropItemColours && kind.colour != 0
                    ? 0xFF000000 | kind.colour : Colours.argb(display.floorDropColour, 0xFF55FFAA);
				markers.add(new Marker(new AABB(pos), label,
					colour, Style.WAYPOINT, seeThrough));
				if (seeThrough) shown++;
			}
			logFloorRenderDiagnostic(drops, shown, biome, session);
		}
		addLearnedCandidates(markers);
		return markers;
	}

	/** Review overlay ignores ordinary biome, completion, Safe Mode, and Sparkling filters. */
	private static void addLearnedCandidates(List<Marker> markers) {
		if (!ConfigManager.get().advanced.testingShowLearnedCandidates || !SafariLocation.inside()) return;
		for (StaticEntityCatalog.Candidate candidate : StaticEntityCatalog.learnedCandidates()) {
			if (!"Hideonfloor".equals(candidate.critter())) continue;
			BlockPos pos = candidate.pos();
			markers.add(new Marker(new AABB(pos).inflate(0.06), "New " + candidate.critter() + " (Review)",
				LEARNED_CANDIDATE_COLOUR, Style.WAYPOINT, true, true, true));
		}
	}

    /** Explain filtering without recording every position or doing work with logging off. */
    private static void logFloorRenderDiagnostic(List<BlockPos> drops, int shown,
            SafariBiome biome, SafariSession session) {
        if (!DebugLog.isEnabled()) return;
        long now = System.currentTimeMillis();
        Long last = lastDiagnosticLog.get("FLOOR");
        if (last != null && now - last < 1000) return;
        lastDiagnosticLog.put("FLOOR", now);
        var counts = new java.util.EnumMap<FloorDropPattern.Kind, int[]>(FloorDropPattern.Kind.class);
        var config = ConfigManager.get();
        for (BlockPos pos : drops) {
            boolean possible = SafeMode.floorDrops() && !FloorDrops.isConfirmedVisible(pos);
            var kind = possible ? FloorDropPattern.Kind.UNKNOWN : FloorDrops.content(pos);
            int reason = possible && config.display.hidePossibleWaypoints ? 3
                : !FloorDrops.markerEnabled(kind) ? 1
                : SparklingMode.hideFloorDrop(biome, session, kind) ? 2 : 0;
            counts.computeIfAbsent(kind, ignored -> new int[4])[reason]++;
        }
        StringBuilder detail = new StringBuilder();
        counts.forEach((kind, values) -> detail.append(' ').append(kind).append('=')
            .append(java.util.Arrays.toString(values)));
        DebugLog.line("FLOOR", "render biome=" + biome + " safeMode=" + SafeMode.floorDrops()
            + " known=" + drops.size() + " shown=" + shown + " mode=" + RunMode.current()
            + " lootEnabled=" + config.display.floorDropLoot + " questEnabled=" + config.display.floorDropQuestItems
            + " alwaysCritters=" + config.sparkling.sparklingAlwaysActiveCritters
            + " alwaysMarkers=" + config.sparkling.sparklingAlwaysActiveWaypoints
            + " coinsHeld=" + SafariObjectives.shiningCoinsHeld() + " gimmiegoldCaught=" + (session != null && session.caughtByParty(dev.serko.safariutils.data.Critters.byName("Gimmiegold")))
            + " incense=" + SafariObjectives.incenseHeld() + " candles=" + SafariObjectives.incenseUsed()
            + " ordinaryDoomHidden=" + SparklingMode.hideOrdinarySpecies(dev.serko.safariutils.data.Critters.byName("Doomspiral"), session)
            + " partyObjectiveSatisfied=" + dev.serko.safariutils.api.PartyItemSyncProviders.objectiveAllowsFloorDropHide(biome)
            + " counts[shown,disabled,unneeded,possibleHidden]=" + detail);
    }

	/** Logs marker eligibility once per second while output logging is enabled. */
	private static final java.util.Map<String, Long> lastDiagnosticLog = new java.util.HashMap<>();

	private static void logRenderDiagnostic(String tag, int total, int shown, SafariBiome biome, boolean safeMode) {
		if (!DebugLog.isEnabled()) return;
		long now = System.currentTimeMillis();
		Long last = lastDiagnosticLog.get(tag);
		if (last != null && now - last < 1000) return;
		lastDiagnosticLog.put(tag, now);
		DebugLog.line(tag, "render biome=" + biome + " safeMode=" + safeMode
			+ " known=" + total + " shown=" + shown);
	}

	/**
	 * The number of failed attempts on a rarity Hypixel guarantees a catch by, so
	 * showing "1/20" against a Doomspiral means one more failure and the next capsule
	 * is certain. Read off in-game observation, not documented anywhere the way the
	 * rarities and colours are — the Uncommon and Rare numbers are fairly solid, the
	 * Epic and Legendary ones less so, and worth correcting if wrong.
	 */
	public static int pityThreshold(Critter.Rarity rarity) {
		return switch (rarity) {
			case UNCOMMON -> 2;
			case RARE -> 3;
			case EPIC -> 5;
			case LEGENDARY -> 20;
			case COMMON -> 1;
		};
	}

	/** Shared pity-title policy for live, remembered, shrinking and recatch markers. */
	public static String pityLabel(Critter critter, java.util.UUID entityId) {
		if (!ConfigManager.get().display.hitboxPityTitle) return "";
		// Guaranteed catches cannot escape or build useful pity. This includes
		// Uncommons when the configured Eagle bonus raises their chance above 100%.
		if (CritterCatchRules.guaranteedWithoutPity(critter)) return "";
		return " (" + CritterState.pityFor(entityId) + "/" + pityThreshold(critter.rarity()) + ")";
	}

	private static Marker block(BlockPos pos, String label, int colour) {
		return new Marker(new AABB(pos), label, colour, Style.WAYPOINT);
	}

	/** Catalog keys can name the solid floor below a mound rather than its airspace. */
	private static BlockPos moundDisplayPos(net.minecraft.client.Minecraft client, BlockPos catalogPos) {
		// This reviewed catalog anchor is the supporting block even before its chunk loads.
		if (catalogPos.equals(new BlockPos(-80, 57, 61))) return catalogPos.above();
		if (client.level != null && client.level.isLoaded(catalogPos)
			&& !client.level.getBlockState(catalogPos)
				.getCollisionShape(client.level, catalogPos).isEmpty()
			&& client.level.getBlockState(catalogPos.above())
				.getCollisionShape(client.level, catalogPos.above()).isEmpty()) {
			return catalogPos.above();
		}
		Vec3 exact = MoundSpotter.exactMound(catalogPos);
		return exact == null ? catalogPos : BlockPos.containing(exact);
	}

	/**
	 * Marks the walls of one set that are still standing.
	 *
	 * <p>A broken wall leaves air behind, and air is also what an unloaded chunk reports,
	 * so only walls confirmed to still hold a block are marked — never a guess.
	 */
	private static void addWalls(List<Marker> markers, WallTracker walls, SafariBiome biome, int colour) {
		if (biome != walls.biome()) return;
		SafariSession session = SessionManager.current();
        LitterbugTimers.addMarkers(markers);
		if (walls == WallTracker.SNOOPER && SparklingMode.hideSnoozleWalls(session)) return;
		if (walls == WallTracker.TROODON && SparklingMode.hideTroodonWalls(session)) return;
		for (WallTracker.Wall wall : walls.walls()) {
			boolean possible = wall.state() == WallTracker.State.UNKNOWN
				&& (walls == WallTracker.SNOOPER ? SafeMode.snoozleWalls() : SafeMode.troodonWalls());
			if (wall.state() != WallTracker.State.INTACT && !possible) continue;
			if (possible && ConfigManager.get().display.hidePossibleWaypoints) continue;
			BlockPos markerPos = walls == WallTracker.SNOOPER ? wall.pos().above() : wall.pos();
			markers.add(block(markerPos, walls.name() + " wall", colour));
		}
	}
}
