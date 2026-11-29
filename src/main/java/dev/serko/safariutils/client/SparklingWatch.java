package dev.serko.safariutils.client;

import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;

import java.util.HashSet;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import dev.serko.safariutils.data.Critter;
import dev.serko.safariutils.data.SafariBiome;

/** Detects, alerts, and retains Sparkling critters until an authoritative catch. */
public final class SparklingWatch {
	private static final long CAUGHT_THEME_MILLIS = 2_500L;
	private static final long REPLACEMENT_GRACE_MILLIS = 10_000L;


	/** Labels already called out, so it announces once rather than every sweep. */
	private static final Set<UUID> announcedLabels = new HashSet<>();
	private static final Set<UUID> announcedBodies = new HashSet<>();
	/** Exact label ownership survives temporary loss/re-pairing of a body. */
	private static final Map<UUID, UUID> individualByLabel = new LinkedHashMap<>();
	private static final Set<UUID> deferredCapsuleLabels = new HashSet<>();
	private static final Map<UUID, Long> pendingBodylessLabels = new LinkedHashMap<>();
	/** Finds whose user-facing alerts have fired after genuine visual confirmation. */
	private static final Set<UUID> visuallyAnnounced = new HashSet<>();
    /** Local presentation must never wait for shared chat-origin reconciliation. */
    private static final Set<UUID> locallyPresented = new HashSet<>();
	/** Detected individuals retained until an authoritative catch removes each one. */
	private static final Map<UUID, Outstanding> outstanding = new LinkedHashMap<>();
    private static final Map<UUID, String> pendingFoundChat = new LinkedHashMap<>();
    private static final Map<UUID, Long> awaitingSnapshot = new LinkedHashMap<>();
    static boolean alertSnapshotReady(boolean ready, boolean solo, boolean supported, long elapsed) {
        return ready || solo || !supported || elapsed >= 3_000L;
    }
    /** Exact captured body/appearance aliases, retained only for this visit. */
    private static final Set<UUID> resolvedIndividuals = new HashSet<>();
	/** A throw/breakout commonly replaces the same critter's entity IDs. */
	private static final Map<Critter, Long> replacementExpectedUntil = new LinkedHashMap<>();
	/** Current scan only; retained discoveries must not imply a nearby entity. */
	private static final Map<UUID, Critter> nearbyIndividuals = new LinkedHashMap<>();
	private static long caughtThemeUntil;
    private static long pendingRemoteCatches;
    static void remoteCaught(long mask) { pendingRemoteCatches |= mask; }
    private static void reconcileRemoteCatches() {
        if (pendingRemoteCatches == 0) return;
        for (Critter species : dev.serko.safariutils.data.Critters.selectionOrder()) {
            long bit = dev.serko.safariutils.data.Critters.selectionMask(species);
            if ((pendingRemoteCatches & bit) == 0) continue;
            var entries = outstanding.entrySet().stream().filter(e -> e.getValue().critter() == species).toList();
            if (entries.isEmpty()) { pendingRemoteCatches &= ~bit; continue; }
            // Species-only reports cannot select among distinct observed individuals.
            if (entries.size() != 1) { pendingRemoteCatches &= ~bit; continue; }
            UUID owner = entries.getFirst().getKey();
            boolean live = CritterEntities.all(species).stream().anyMatch(s -> keyOf(s).equals(owner)
                && !CritterEntities.isCaptureScaffolding(s) && !CritterEntities.isRemoteCaptureLabel(s)
                && !s.body().isRemoved());
            if (live) continue;
            onCaptureResolved(species, owner, owner, CritterState.Outcome.CAUGHT, false);
            pendingRemoteCatches &= ~bit;
            DebugLog.line("SPARKLING", "remote catch retired remembered individual " + species.name());
        }
    }
	private static long lastScan = Long.MIN_VALUE;
	private static long lastConfigRevision = Long.MIN_VALUE;
	private record Outstanding(Critter critter, BlockPos pos, boolean visiblyConfirmed, long seenAt) {
        Outstanding(Critter critter, BlockPos pos, boolean visiblyConfirmed) {
            this(critter, pos, visiblyConfirmed, dev.serko.safariutils.state.MonotonicTime.nowMillis());
        }
    }

	private SparklingWatch() {
	}

	/** Intentionally runs for the whole Safari visit, including before ticket use. */
	public static void tick() {
		// The shared entity scan can still contain the last visit until its next sweep.
		if (!SafariLocation.inside() || !discoveryAllowed(dev.serko.safariutils.state.SafariRuntimeState.current().phase())) return;
		long now = dev.serko.safariutils.state.MonotonicTime.nowMillis();
        reconcileRemoteCatches();
        awaitingSnapshot.keySet().retainAll(outstanding.keySet());
        flushFoundChat();
		replacementExpectedUntil.entrySet().removeIf(entry -> now > entry.getValue());
		long scan = CritterEntities.scanRevision();
		long configRevision = ConfigManager.revision();
		if (scan == lastScan && configRevision == lastConfigRevision) return;
		lastScan = scan;
		lastConfigRevision = configRevision;
		Set<UUID> visibleKeys = new HashSet<>();
		Map<UUID, CritterEntities.Sighting> bestByIndividual = new LinkedHashMap<>();
		for (CritterEntities.Sighting sighting : CritterEntities.all()) {
			if (!isSparkling(sighting)) continue;
			if (CritterEntities.isRemoteCaptureLabel(sighting)) {
				if (deferredCapsuleLabels.add(sighting.label().getUUID()) && DebugLog.isEnabled())
					DebugLog.line("SPARKLING", "deferred capsule label " + sighting.critter().name()
						+ " label=" + shortId(sighting.label().getUUID()));
				continue;
			}
			if (sighting.mob() == null || sighting.mob() instanceof net.minecraft.world.entity.Display.ItemDisplay) {
				UUID label = sighting.label().getUUID();
				long firstSeen = pendingBodylessLabels.computeIfAbsent(label, ignored -> now);
				// Metadata and the item display can arrive in different packets/scans.
				// Once recognized, a capsule-only label stays suppressed until a real body returns.
				if (!bodylessReady(deferredCapsuleLabels.contains(label), now - firstSeen)) continue;
			} else pendingBodylessLabels.remove(sighting.label().getUUID());
			if (CritterEntities.isCaptureScaffolding(sighting)) continue;
			bestByIndividual.merge(keyOf(sighting), sighting,
				(first, second) -> sightingScore(second) > sightingScore(first) ? second : first);
		}
		pendingBodylessLabels.keySet().removeIf(label -> CritterEntities.sightingFor(label) == null);
		List<CritterEntities.Sighting> sparklingSightings = new ArrayList<>(bestByIndividual.values());
		for (CritterEntities.Sighting sighting : sparklingSightings) visibleKeys.add(keyOf(sighting));
		for (CritterEntities.Sighting sighting : sparklingSightings) {
			boolean visiblyConfirmed = visuallyConfirmed(sighting);
			if (SafeMode.sparklingCritters()) {
				// A dormant hidden species has no player-visible name tag. Its internal
				// label must not reveal a Sparkling through terrain before the body itself
				// is in direct view.
				if (!visiblyConfirmed) continue;
			}
			// Keep exact label ownership as the body appears or temporarily disappears.
			UUID labelId = sighting.label().getUUID();
			UUID bodyId = sighting.mob() == null ? null : sighting.mob().getUUID();
			UUID key = keyOf(sighting);
            UUID replacement = labelReplacement(sighting.critter(), labelId, key, visibleKeys);
            if (replacement == null) for (UUID textureId : sighting.textureIds()) {
                replacement = labelReplacement(sighting.critter(), textureId, key, visibleKeys);
                if (replacement != null) break;
            }
            // A remote throw may replace every UUID without exposing a capsule interaction to us.
            // Only infer continuity for a recent, uniquely paired disappearance and reappearance.
            if (replacement == null && !outstanding.containsKey(key)) {
                var previous = recentMissing(sighting.critter(), sighting.body().blockPosition(), visibleKeys, now);
                if (previous != null && sparklingSightings.stream().noneMatch(other ->
                        other != sighting && other.critter() == sighting.critter()
                        && previous.getValue().pos().distSqr(other.body().blockPosition()) <= 9))
                    replacement = previous.getKey();
            }
            boolean knownId = announcedLabels.contains(labelId) || bodyId != null && announcedBodies.contains(bodyId);
            knownId |= rememberTextureAliases(sighting.textureIds(), key);
			BlockPos pos = sighting.body().blockPosition();
			if (outstanding.containsKey(key)) {
				Outstanding previous = outstanding.get(key);
				outstanding.put(key, new Outstanding(sighting.critter(), pos,
					visiblyConfirmed || previous.visiblyConfirmed()));
				announcedLabels.add(labelId);
				individualByLabel.put(labelId, key);
				if (bodyId != null) announcedBodies.add(bodyId);
				postVisibleFoundAlerts(sighting, key);
				continue;
			}
			announcedLabels.add(labelId);
			if (bodyId != null) announcedBodies.add(bodyId);
            // Body replacements are individual transitions; simultaneous visible bodies never merge.
			if (replacement != null) {
				Outstanding previous = outstanding.get(replacement);
                onBodyReplaced(sighting.critter(), replacement, key);
                outstanding.put(key, new Outstanding(sighting.critter(), pos,
                    visiblyConfirmed || previous.visiblyConfirmed()));
                individualByLabel.put(labelId, key);
				replacementExpectedUntil.remove(sighting.critter());
				DebugLog.line("SPARKLING", "replacement " + sighting.critter().name()
					+ " old=" + shortId(replacement) + " new=" + shortId(key)
					+ " pos=" + pos(pos));
				postVisibleFoundAlerts(sighting, key);
				continue;
			}
			if (knownId) continue;
			individualByLabel.put(labelId, key);
			outstanding.put(key, new Outstanding(sighting.critter(), pos, visiblyConfirmed));
			if (DebugLog.isEnabled()) DebugLog.line("SPARKLING", "found " + sighting.critter().name()
				+ " label=" + shortId(labelId) + " body=" + shortId(bodyId)
				+ " key=" + shortId(key) + " pos=" + pos(pos)
				+ " source=" + ParticleDiagnostics.source(sighting)
                + " ticket=" + (dev.serko.safariutils.session.SessionManager.current() != null)
                + " distance=" + (Minecraft.getInstance().player == null ? -1
                    : (int)Math.sqrt(sighting.body().distanceToSqr(Minecraft.getInstance().player))));
			PartySparklingDiscoveries.discovered(sighting.critter());
			postVisibleFoundAlerts(sighting, key);
		}
		nearbyIndividuals.clear();
		for (var sighting : sparklingSightings) {
			if (isOutstanding(sighting) && (!SafeMode.nearbyCounts() || visuallyConfirmed(sighting)))
				nearbyIndividuals.put(keyOf(sighting), sighting.critter());
		}
	}

    private static boolean rememberTextureAliases(Set<UUID> aliases, UUID owner) {
        boolean known = false;
        for (UUID alias : aliases) {
            known |= announcedLabels.contains(alias);
            individualByLabel.put(alias, owner);
            announcedLabels.add(alias);
        }
        return known;
    }

	static boolean bodylessReady(boolean knownCapsule, long ageMillis) {
		return !knownCapsule && ageMillis >= 500;
	}

	/** Direct evidence retained independently from whichever mode is currently displayed. */
	private static boolean visuallyConfirmed(CritterEntities.Sighting sighting) {
		if ("Hideyho".equals(sighting.critter().name())) {
			return VisibilityCheck.canSee(HideyhoSolver.target(sighting));
		}
		boolean mobVisible = bodyVisible(sighting);
		return SafeMode.hiddenSpecies(sighting.critter())
			? mobVisible : mobVisible || VisibilityCheck.canSeeVisibleName(sighting.label());
	}

	/** Duplico's body sits inside its disguise, so its prop-aware sight test is required. */
	private static boolean bodyVisible(CritterEntities.Sighting sighting) {
		if (sighting.mob() == null) return false;
		return "Duplico".equals(sighting.critter().name())
			? VisibilityCheck.canSeeDecoratedEntity(sighting.mob())
			: VisibilityCheck.canSee(sighting.mob());
	}

	private static boolean presentable(Outstanding entry) {
		return entry.visiblyConfirmed() || !SafeMode.sparklingCritters();
	}

	static UUID keyOf(CritterEntities.Sighting sighting) {
		return sighting.mob() == null ? sighting.label().getUUID() : sighting.mob().getUUID();
	}

    static boolean discoveryAllowed(dev.serko.safariutils.state.SafariEpoch.Phase phase) {
        return phase == dev.serko.safariutils.state.SafariEpoch.Phase.VISIT
            || phase == dev.serko.safariutils.state.SafariEpoch.Phase.ACTIVE;
    }

    static boolean resolvedEntity(UUID id) { return id != null && resolvedIndividuals.contains(id); }

	/** Sparkling status from the name tag, or from repeated matching particle packets. */
	static boolean isSparkling(CritterEntities.Sighting sighting) {
		return sighting != null && !resolvedEntity(keyOf(sighting))
            && !resolvedEntity(sighting.label().getUUID())
            && !hasCaughtTexture(sighting.textureIds())
            && (sighting.sparkling() || ParticleDiagnostics.confirms(sighting));
	}

    private static boolean hasCaughtTexture(Set<UUID> aliases) {
        for (UUID alias : aliases) if (resolvedEntity(alias)) return true;
        return false;
    }

    private static Map.Entry<UUID,Outstanding> recentMissing(Critter species, BlockPos pos, Set<UUID> visible, long now) {
        Map.Entry<UUID,Outstanding> candidate = null;
        for (var entry : outstanding.entrySet()) {
            Outstanding old = entry.getValue();
            if (old.critter() != species || visible.contains(entry.getKey()) || now - old.seenAt() > 10_000
                    || old.pos().distSqr(pos) > 9) continue;
            if (candidate != null) return null;
            candidate = entry;
        }
        return candidate;
    }

	/** Exact retained label evidence only; proximity cannot choose between peers. */
	private static UUID labelReplacement(Critter critter, UUID label, UUID key, Set<UUID> visibleKeys) {
		UUID owner = individualByLabel.get(label);
		Outstanding previous = outstanding.get(owner);
		return previous != null && previous.critter() == critter && !owner.equals(key)
			&& !visibleKeys.contains(owner) ? owner : null;
	}

	/** Prefers a real, non-capture body over the duplicate labels used during transitions. */
	private static int sightingScore(CritterEntities.Sighting sighting) {
		boolean captureScaffolding = CritterEntities.isCaptureScaffolding(sighting);
		int score = !captureScaffolding && outstanding.containsKey(keyOf(sighting)) ? 100 : 0;
		if (!captureScaffolding) score += 40;
		else score -= 100;
		// Repeating particles follow the actual moving critter and therefore outweigh
		// an older nearest-body pairing when several same-species mobs overlap.
		if (ParticleDiagnostics.confirms(sighting)) score += 400;
		else if (sighting.sparkling()) score += 150;
		if (sighting.mob() != null) score += 20;
		if (sighting.mob() != null && CritterEntities.isVerifiedBody(sighting.critter(), sighting.mob())) {
			score += 10;
		}
		if (visuallyConfirmed(sighting)) score += 5;
		return score;
	}

	/** Suppresses provisional bodyless markers during a locally observed capture transition. */
	public static void onCaptureInteraction(Critter critter) {
		if (critter == null || outstanding.values().stream()
			.noneMatch(entry -> entry.critter() == critter)) return;
		replacementExpectedUntil.put(critter,
			dev.serko.safariutils.state.MonotonicTime.nowMillis() + REPLACEMENT_GRACE_MILLIS);
	}

	/** A bodyless label is trustworthy except while Hypixel is replacing it with a capsule. */
	static boolean provisionalMarkerAllowed(Critter critter) {
		return critter != null && !replacementExpectedUntil.containsKey(critter);
	}

	/** Safe Mode waits for sight; Extra announces the first trustworthy remote detection. */
	private static void postVisibleFoundAlerts(CritterEntities.Sighting sighting, UUID key) {
		if (visuallyAnnounced.contains(key)) return;
		boolean visible = bodyVisible(sighting)
			|| !SafeMode.hiddenSpecies(sighting.critter())
				&& VisibilityCheck.canSeeVisibleName(sighting.label())
			// Hideyho arrives as the named player entity itself rather than a separate
			// visible-name label/body pair.
			|| "Hideyho".equals(sighting.critter().name())
				&& VisibilityCheck.canSee(sighting.label());
		if (SafeMode.sparklingCritters() && !visible) return;

        var position = sighting.body().position();
        if (locallyPresented.add(key)) PartySparklingDiscoveries.presentLocal(sighting.critter(), position);
        // Only outgoing Found chat waits to learn whether the room already knew.
        long now = dev.serko.safariutils.state.MonotonicTime.nowMillis();
        long since = awaitingSnapshot.computeIfAbsent(key, ignored -> now);
        boolean ready = dev.serko.safariutils.api.PartySyncNetworks.sparklingSnapshotReady();
        boolean solo = dev.serko.safariutils.state.PartyState.snapshot().status()
            == dev.serko.safariutils.state.PartySnapshot.Status.SOLO;
        if (!alertSnapshotReady(ready, solo, dev.serko.safariutils.api.PartySyncNetworks.supported(), now - since)) return;
		SafariConfig config = ConfigManager.get();
        awaitingSnapshot.remove(key);
        if (!ready && !solo) DebugLog.line("SPARKLING", "local alert fallback without room snapshot " + sighting.critter().name());
		visuallyAnnounced.add(key);
		boolean sharedFirst = !PartySparklingDiscoveries.claimFoundChat(sighting.critter());
		boolean ticketWindowClosed = dev.serko.safariutils.session.SessionManager.current() == null
            && dev.serko.safariutils.session.SessionManager.ticketWindowRemainingMillis() <= 0;
		if (ticketWindowClosed) {
			StructuredDiagnostics.decision("party-sparkling", "local-alert-suppressed",
				sighting.critter().name() + " reason=ticket-window-closed");
			return;
		}
        // A teammate's find still needs a banner on this client, but only its
        // originator sends the party-chat Found message.
        if (sharedFirst) {
            StructuredDiagnostics.decision("party-sparkling", "found-chat-suppressed",
                sighting.critter().name() + " reason=already-shared");
            return;
        }
		DebugLog.line("SPARKLING", (visible ? "visually announced " : "remotely announced ")
			+ sighting.critter().name()
			+ " key=" + shortId(key) + " biome=" + SafariLocation.biome());
        String message = AlertText.spawn(config.sparkling.sparklingDetectedChatText, sighting.critter().name(), position);
        if (config.sparkling.detected() != SafariConfig.Broadcast.NONE && TicketTrading.waitingForWarpGuests()) {
            pendingFoundChat.put(key, message);
            DebugLog.line("SPARKLING", "found chat deferred until trading guests arrive: " + sighting.critter().name());
        } else EncounterAlerts.post(config.sparkling.detected(), message);
	}

    private static void flushFoundChat() {
        if (pendingFoundChat.isEmpty()) return;
        pendingFoundChat.keySet().removeIf(key -> !outstanding.containsKey(key));
        if (pendingFoundChat.isEmpty() || TicketTrading.waitingForWarpGuests()) return;
        for (String message : pendingFoundChat.values()) EncounterAlerts.post(ConfigManager.get().sparkling.detected(), message);
        DebugLog.line("SPARKLING", "released deferred found chat count=" + pendingFoundChat.size());
        pendingFoundChat.clear();
    }

	/** Sends the lifetime-aware catch line through its independently selected chat. */
	public static void postCaught(String message) {
		EncounterAlerts.postDelayed(ConfigManager.get().sparkling.caught(), message, 250);
	}

	/** Keeps the special HUD frame briefly after the detected critter is caught. */
	public static void onCaught(Critter critter) { onCaught(critter, false); }

    public static void onCaught(Critter critter, boolean teammateCatch) {
        // Shared catches never resolve a local capsule attempt. Consume only an
        // unambiguous individual; do not guess ownership among same-species peers.
        // Hideyho has one interaction-only individual and no capsule resolution.
        // Retire its exact appearance aliases too, so the reward's lingering label
        // cannot rediscover it before the server removes the entity.
        if (teammateCatch || "Hideyho".equals(critter.name())) resolveSharedCatch(critter);
        // Other local catches are resolved by CaptureEffects using the exact body.
        if (outstanding.values().stream().noneMatch(entry -> entry.critter() == critter))
            PartySparklingDiscoveries.caught(critter);
        DebugLog.line("SPARKLING", "caught announcement " + critter.name() + " remaining=" + outstanding.size());
		replacementExpectedUntil.remove(critter);
		caughtThemeUntil = dev.serko.safariutils.state.MonotonicTime.nowMillis() + CAUGHT_THEME_MILLIS;
		FullScreenAlert.show("SPARKLING!", critter.name(), null, FullScreenAlert.SPARKLING);
	}

    private static void resolveSharedCatch(Critter species) {
        UUID only = null;
        for (var entry : outstanding.entrySet()) {
            if (entry.getValue().critter() != species) continue;
            if (only != null) {
                DebugLog.line("SPARKLING", "shared catch identity ambiguous " + species.name());
                return;
            }
            only = entry.getKey();
        }
        if (only != null) onCaptureResolved(species, only, only, CritterState.Outcome.CAUGHT);
    }

	/** Transfers a discovery and its pending or completed alerts to the replacement body. */
    static void onBodyReplaced(Critter species, UUID before, UUID after) {
        if (before == null || after == null || before.equals(after)) return;
        Outstanding previous=outstanding.get(before);
        if(previous==null || previous.critter()!=species) return;
        outstanding.remove(before);
        outstanding.putIfAbsent(after,previous);
        announcedBodies.add(after);
        transferAliases(before, after);
        if(visuallyAnnounced.remove(before)) visuallyAnnounced.add(after);
    }

    private static void transferAliases(UUID before, UUID after) {
        if (locallyPresented.remove(before)) locallyPresented.add(after);
        Long waitingSince = awaitingSnapshot.remove(before);
        if (waitingSince != null) awaitingSnapshot.merge(after, waitingSince, Math::min);
        String pending = pendingFoundChat.remove(before);
        if (pending != null) pendingFoundChat.put(after, pending);
        individualByLabel.replaceAll((alias, owner) -> owner.equals(before) ? after : owner);
        individualByLabel.put(before, after);
    }

    static void onCaptureResolved(Critter species, UUID before, UUID after, CritterState.Outcome outcome) {
        onCaptureResolved(species, before, after, outcome, true);
    }
    private static void onCaptureResolved(Critter species, UUID before, UUID after, CritterState.Outcome outcome, boolean publish) {
        if(outcome!=CritterState.Outcome.CAUGHT) return;
        boolean removed=false;
        for (UUID id : new UUID[]{before, after}) {
            if (id == null) continue;
            UUID owner = individualByLabel.getOrDefault(id, id);
            Outstanding entry = outstanding.get(owner);
            if (entry != null && entry.critter() == species) {
                outstanding.remove(owner); visuallyAnnounced.remove(owner); announcedBodies.add(owner);
                resolvedIndividuals.add(owner);
                resolvedIndividuals.add(id);
                individualByLabel.forEach((alias, target) -> {
                    if (target.equals(owner)) resolvedIndividuals.add(alias);
                });
                removed = true;
            }
        }
        if(removed) {
            DebugLog.line("SPARKLING", "resolved individual " + species.name()+" body="+shortId(before)+" remaining="+outstanding.size());
            if(publish && outstanding.values().stream().noneMatch(entry -> entry.critter()==species))
                PartySparklingDiscoveries.caught(species);
        }
    }

	public static boolean hudThemeActive() {
		return SafariLocation.inside() && (hasOutstanding()
            || dev.serko.safariutils.state.MonotonicTime.nowMillis() < caughtThemeUntil);
	}

	/** Kept as an alias for callers concerned specifically with the Missing HUD. */
	public static boolean missingHudThemeActive() {
		return hudThemeActive();
	}

	public static boolean hasOutstanding() {
        if (PartySparklingDiscoveries.sharedMask() != 0) return true;
        for (Outstanding entry : outstanding.values()) if (presentable(entry)) return true;
        return false;
    }

    /** Uses the existing scan cache; catches invalidate membership immediately. */
    static Map<Critter, Integer> nearbyCounts() {
        Map<Critter, Integer> counts = new LinkedHashMap<>();
        nearbyIndividuals.forEach((id, critter) -> {
            Outstanding entry = outstanding.get(id);
            if (entry != null && presentable(entry)) counts.merge(critter, 1, Integer::sum);
        });
        return counts;
    }

    public static Map<Critter, Integer> outstandingCounts() {
		Map<Critter, Integer> counts = new LinkedHashMap<>();
		outstanding.values().stream().filter(SparklingWatch::presentable).map(Outstanding::critter)
			.forEach(critter -> counts.merge(critter, 1, Integer::sum));
		long shared = PartySparklingDiscoveries.sharedMask();
		dev.serko.safariutils.data.Critters.selectionOrder().stream()
			.filter(c -> (shared & dev.serko.safariutils.data.Critters.selectionMask(c)) != 0)
			.forEach(c -> counts.putIfAbsent(c, 1));
		return counts;
	}

	/** Single-species objective checks must not allocate a biome map on every marker. */
	static int outstandingCount(Critter critter) {
		int count = 0;
		for (Outstanding entry : outstanding.values())
			if (entry.critter().equals(critter) && presentable(entry)) count++;
		if (count == 0 && (PartySparklingDiscoveries.sharedMask()
			& dev.serko.safariutils.data.Critters.selectionMask(critter)) != 0) return 1;
		return count;
	}

	/** Whether this live sighting belongs to a Sparkling that has been announced but not caught. */
	static boolean isOutstanding(CritterEntities.Sighting sighting) {
		Outstanding entry = outstanding.get(keyOf(sighting));
		return isSparkling(sighting) && entry != null && presentable(entry);
	}

	/** Sparkling styling is active only while this individual remains outstanding. */
	static boolean presentsAsSparkling(CritterEntities.Sighting sighting) {
		return isOutstanding(sighting);
	}

	/** How far the alerted critter is, for the player's own line. Unused when none. */
	public static double distanceTo(BlockPos pos) {
		Minecraft client = Minecraft.getInstance();
		if (client.player == null) return -1;
		return Math.sqrt(client.player.position()
			.distanceToSqr(pos.getX() + 0.5, pos.getY() + 0.5, pos.getZ() + 0.5));
	}

    /** Headless lifecycle regression: same species, distinct bodies, and exact replacement ownership. */
    static void verifyIndividualTracking() {
        Critter species=dev.serko.safariutils.data.Critters.byName("Driftling");
        UUID first=new UUID(1,1),second=new UUID(1,2),replacement=new UUID(1,3);
        try {
            outstanding.put(first,new Outstanding(species,BlockPos.ZERO,true));
            outstanding.put(second,new Outstanding(species,new BlockPos(1,0,0),true));
            Critter remote = dev.serko.safariutils.data.Critters.byName("Chuckwalla");
            UUID remoteId = new UUID(4,1);
            outstanding.put(remoteId, new Outstanding(remote, new BlockPos(-120, 60, 50), true));
            long seen = outstanding.get(remoteId).seenAt();
            BlockPos returned = new BlockPos(-119, 61, 50);
            if (!remoteId.equals(recentMissing(remote, returned, Set.of(), seen + 4000).getKey())
                    || recentMissing(remote, returned, Set.of(remoteId), seen + 4000) != null
                    || recentMissing(remote, returned, Set.of(), seen + 11000) != null
                    || recentMissing(species, BlockPos.ZERO, Set.of(), seen) != null)
                throw new AssertionError("Remote breakout continuity, live peer, expiry or ambiguity");
            if (!hasOutstanding() || outstandingCounts().getOrDefault(species, 0) != 2
                || outstandingCounts().getOrDefault(remote, 0) != 1)
                throw new AssertionError("Sparkling summary must include every biome without a ticket or player biome");
            nearbyIndividuals.put(first, species);
            if (nearbyCounts().getOrDefault(species, 0) != 1 || nearbyCounts().containsKey(remote))
                throw new AssertionError("Retained or distant Sparkling counted as nearby");
            if (!MissingHud.sparklingCountLabel(2, 1).equals("1 Near · 1 Found")
                    || !MissingHud.sparklingCountLabel(1, 1).equals("1 Near")
                    || !MissingHud.sparklingCountLabel(1, 0).equals("1 Found"))
                throw new AssertionError("Sparkling proximity summary");
            nearbyIndividuals.clear();
            if (!nearbyCounts().isEmpty() || outstandingCounts().getOrDefault(species, 0) != 2)
                throw new AssertionError("Losing detection range lost retained discoveries");
            long revision = PartySparklingDiscoveries.localRevision();
            remoteCaught(dev.serko.safariutils.data.Critters.selectionMask(remote));
            reconcileRemoteCatches();
        awaitingSnapshot.keySet().retainAll(outstanding.keySet());
            if (outstanding.containsKey(remoteId) || !resolvedEntity(remoteId)
                || PartySparklingDiscoveries.localRevision() != revision)
                throw new AssertionError("Remote catch must retire distant identity without echoing local evidence");
            remoteCaught(dev.serko.safariutils.data.Critters.selectionMask(species));
            reconcileRemoteCatches();
        awaitingSnapshot.keySet().retainAll(outstanding.keySet());
            if (outstanding.size() != 2 || pendingRemoteCatches != 0)
                throw new AssertionError("Ambiguous remote catch must not guess or later consume a survivor");
            UUID authoritativeReplacement = new UUID(7, 1);
            locallyPresented.add(first);
            visuallyAnnounced.add(first);
            CaptureEffects.LIVE.reassign(-1L, species, first, authoritativeReplacement,
                new net.minecraft.world.phys.AABB(BlockPos.ZERO), new net.minecraft.world.phys.AABB(BlockPos.ZERO), true, 1);
            if (outstanding.containsKey(first) || !outstanding.containsKey(authoritativeReplacement)
                    || !locallyPresented.contains(authoritativeReplacement)
                    || !visuallyAnnounced.contains(authoritativeReplacement))
                throw new AssertionError("Authoritative capture replacement lost discovery identity or alert state");
            onCaptureResolved(species, first, authoritativeReplacement, CritterState.Outcome.CAUGHT, false);
            if (outstanding.containsKey(authoritativeReplacement) || !outstanding.containsKey(second))
                throw new AssertionError("Replacement catch failed to retire only its own discovery");
            outstanding.put(first, new Outstanding(species, BlockPos.ZERO, true));
            UUID texture = new UUID(3,1);
            locallyPresented.add(first);
            transferAliases(first, replacement);
            if (!locallyPresented.contains(replacement) || locallyPresented.contains(first))
                throw new AssertionError("Breakout replacement repeated the immediate local presentation");
            transferAliases(replacement, first);
            if (rememberTextureAliases(Set.of(texture), first)) throw new AssertionError("First appearance suppressed as duplicate");
            if (!rememberTextureAliases(Set.of(texture), first)) throw new AssertionError("Repeated appearance lost deduplication");
            if (!first.equals(labelReplacement(species, texture, replacement, Set.of(second))))
                throw new AssertionError("Texture-only discovery lost identity when name/body arrives");
            UUID label = new UUID(2,1);
            individualByLabel.put(label, first);
            if(labelReplacement(species,label,replacement,Set.of(first,second))!=null)
                throw new AssertionError("Simultaneous Sparkling bodies merged");
            if(!first.equals(labelReplacement(species,label,replacement,Set.of(second))))
                throw new AssertionError("Exact label lost replacement ownership");
            if(labelReplacement(species,new UUID(2,2),replacement,Set.of(second))!=null)
                throw new AssertionError("Unrelated label stole Sparkling identity");
            if(bodylessReady(false,0) || bodylessReady(false,499) || !bodylessReady(false,500)
                    || bodylessReady(true,10000))
                throw new AssertionError("Capsule metadata ordering can create a fresh Sparkling");
            if(!CritterEntities.capsuleLabelOffset(0,1.5,0)
                    || CritterEntities.capsuleLabelOffset(2,1.5,0))
                throw new AssertionError("Remote capsule label bounds");
            resolveSharedCatch(species);
            if(outstanding.size()!=2) throw new AssertionError("Ambiguous shared catch consumed a peer");
            onBodyReplaced(species,first,replacement);
            if(outstanding.size()!=2 || outstanding.containsKey(first) || !outstanding.containsKey(replacement)
                    || !replacement.equals(individualByLabel.get(label)))
                throw new AssertionError("Sparkling replacement lost an individual");
            onCaptureResolved(species,replacement,replacement,CritterState.Outcome.BREAKOUT);
            if(outstanding.size()!=2) throw new AssertionError("Breakout removed a Sparkling");
            nearbyIndividuals.put(replacement, species);
            onCaptureResolved(species,replacement,replacement,CritterState.Outcome.CAUGHT);
            if (!nearbyCounts().isEmpty()) throw new AssertionError("Caught Sparkling retained nearby count");
            if(outstanding.size()!=1 || !outstanding.containsKey(second) || !announcedBodies.contains(replacement))
                throw new AssertionError("Catch removed another Sparkling");
            resolveSharedCatch(species);
            if(!outstanding.isEmpty()) throw new AssertionError("Shared catch retained Sparkling HUD");
            resolveSharedCatch(species);
            if(!outstanding.isEmpty()) throw new AssertionError("Repeated shared catch changed state");
            // Recorded Flitter sequence: texture -> bat -> lingering texture, catch names bat.
            UUID appearance = new UUID(5, 1), bat = new UUID(5, 2), peer = new UUID(5, 3);
            outstanding.put(appearance, new Outstanding(species, BlockPos.ZERO, true));
            outstanding.put(peer, new Outstanding(species, new BlockPos(10, 0, 0), true));
            individualByLabel.put(appearance, appearance);
            onBodyReplaced(species, appearance, bat);
            onBodyReplaced(species, bat, appearance);
            onCaptureResolved(species, bat, bat, CritterState.Outcome.CAUGHT);
            if (outstanding.containsKey(appearance) || !outstanding.containsKey(peer)
                    || !resolvedEntity(appearance) || !resolvedEntity(bat) || resolvedEntity(peer)
                    || !hasCaughtTexture(Set.of(appearance, bat)) || hasCaughtTexture(Set.of(peer)))
                throw new AssertionError("Capture must retire the texture/body alias chain without consuming a same-species peer");
            var hideyho = dev.serko.safariutils.data.Critters.byName("Hideyho");
            UUID hideyhoLabel = new UUID(6, 1);
            outstanding.put(hideyhoLabel, new Outstanding(hideyho, BlockPos.ZERO, true));
            individualByLabel.put(hideyhoLabel, hideyhoLabel);
            resolveSharedCatch(hideyho);
            resolveSharedCatch(hideyho);
            if (outstanding.containsKey(hideyhoLabel) || !resolvedEntity(hideyhoLabel)
                    || !outstanding.containsKey(peer))
                throw new AssertionError("Interaction catch must retire Hideyho without a capsule and preserve other Sparklings");
            if (discoveryAllowed(dev.serko.safariutils.state.SafariEpoch.Phase.CLOSED)
                    || !discoveryAllowed(dev.serko.safariutils.state.SafariEpoch.Phase.VISIT)
                    || !discoveryAllowed(dev.serko.safariutils.state.SafariEpoch.Phase.ACTIVE))
                throw new AssertionError("Post-run discoveries suppressed while pre-ticket detection remains enabled");

        } finally {
            pendingRemoteCatches = 0; outstanding.clear();resolvedIndividuals.clear();nearbyIndividuals.clear();announcedBodies.clear();announcedLabels.clear();visuallyAnnounced.clear();locallyPresented.clear();individualByLabel.clear();
        }
    }

	/** A new run has its own sparklings; the last one's are gone. */
	public static void reset() {
		PartySparklingDiscoveries.reset();
		announcedLabels.clear();
		individualByLabel.clear();
		deferredCapsuleLabels.clear();
		pendingBodylessLabels.clear();
		announcedBodies.clear();
		visuallyAnnounced.clear();
        locallyPresented.clear();
		outstanding.clear();
        pendingFoundChat.clear();
        awaitingSnapshot.clear();
        resolvedIndividuals.clear();
		nearbyIndividuals.clear();
		replacementExpectedUntil.clear();
		ParticleDiagnostics.reset();
		caughtThemeUntil = 0;
        pendingRemoteCatches = 0;
		lastScan = Long.MIN_VALUE;
		lastConfigRevision = Long.MIN_VALUE;
		FullScreenAlert.clear();
	}

	private static String shortId(UUID id) {
		return id == null ? "none" : id.toString().substring(0, 8);
	}

	private static String shortId(List<UUID> ids) {
		return ids.isEmpty() ? "none" : ids.stream().map(SparklingWatch::shortId)
			.reduce((first, second) -> first + "," + second).orElse("none");
	}

	private static String pos(BlockPos pos) {
		return pos.getX() + "," + pos.getY() + "," + pos.getZ();
	}
}
