package com.discordnotifications.notifiers;

import com.discordnotifications.DangerLevel;
import com.discordnotifications.NotificationType;
import com.discordnotifications.WildcardList;
import com.discordnotifications.WorldUtils;
import com.google.common.collect.ImmutableSet;
import lombok.Value;
import net.runelite.api.Actor;
import net.runelite.api.Hitsplat;
import net.runelite.api.HitsplatID;
import net.runelite.api.NPC;
import net.runelite.api.NPCComposition;
import net.runelite.api.Player;
import net.runelite.api.Projectile;
import net.runelite.api.Skill;
import net.runelite.api.coords.WorldPoint;
import net.runelite.api.events.ActorDeath;
import net.runelite.api.events.AnimationChanged;
import net.runelite.api.events.HitsplatApplied;
import net.runelite.api.events.InteractingChanged;
import net.runelite.api.events.ProjectileMoved;
import net.runelite.api.events.ScriptPreFired;

import javax.inject.Singleton;
import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.stream.Stream;

@Singleton
public class DeathNotifier extends BaseNotifier
{
	private static final String TOA_WIPE_MESSAGE = "You failed to survive the Tombs of Amascut";
	private static final String TOB_WIPE_MESSAGE = "Your party has failed";
	private static final String DOOM_MESSAGE = "You have been doomed!";
	private static final int TOB_HUD_PORTAL_SCRIPT = 2307;
	private static final int KILLER_WINDOW_TICKS = 17;
	private static final int LANDING_WINDOW_CYCLES = 30;
	// A melee hitsplat lands on the same tick its attack animation starts
	private static final int MELEE_WINDOW_CYCLES = 10;
	private static final Set<Integer> ATTACK_HITSPLATS = ImmutableSet.of(
		HitsplatID.BLOCK_ME, HitsplatID.BLOCK_OTHER,
		HitsplatID.DAMAGE_ME, HitsplatID.DAMAGE_OTHER, HitsplatID.DAMAGE_MAX_ME,
		HitsplatID.DAMAGE_ME_CYAN, HitsplatID.DAMAGE_OTHER_CYAN, HitsplatID.DAMAGE_MAX_ME_CYAN,
		HitsplatID.DAMAGE_ME_ORANGE, HitsplatID.DAMAGE_OTHER_ORANGE, HitsplatID.DAMAGE_MAX_ME_ORANGE,
		HitsplatID.DAMAGE_ME_YELLOW, HitsplatID.DAMAGE_OTHER_YELLOW, HitsplatID.DAMAGE_MAX_ME_YELLOW,
		HitsplatID.DAMAGE_ME_WHITE, HitsplatID.DAMAGE_OTHER_WHITE, HitsplatID.DAMAGE_MAX_ME_WHITE,
		HitsplatID.DAMAGE_ME_POISE, HitsplatID.DAMAGE_OTHER_POISE, HitsplatID.DAMAGE_MAX_ME_POISE
	);

	private WeakReference<Actor> lastTarget = new WeakReference<>(null);
	private int lastTargetTick;
	private boolean targetingLast;
	private final Map<Projectile, Incoming> incoming = new HashMap<>();
	private final Map<NPC, Integer> attackStarts = new WeakHashMap<>();
	private WeakReference<Actor> lastHitSource = new WeakReference<>(null);
	private int lastHitCycle;
	private final List<Hit> pendingHits = new ArrayList<>();
	private boolean deathPending;

	@Override
	public void reset()
	{
		lastTarget.clear();
		lastTargetTick = 0;
		targetingLast = false;
		incoming.clear();
		attackStarts.clear();
		lastHitSource.clear();
		lastHitCycle = 0;
		pendingHits.clear();
		deathPending = false;
	}

	public void onActorDeath(ActorDeath actorDeath)
	{
		Actor actor = actorDeath.getActor();
		if (actor == client.getLocalPlayer())
		{
			// The killing hitsplat, and a melee attacker's animation, come in after the death
			deathPending = true;
		}
		else if (actor == lastTarget.get())
		{
			lastTarget.clear();
		}
	}

	public void onGameTick()
	{
		Player me = client.getLocalPlayer();
		if (me != null)
		{
			for (Hit hit : pendingHits)
			{
				attribute(me, hit);
			}
		}
		pendingHits.clear();

		if (deathPending)
		{
			deathPending = false;
			if (config.includeDeaths())
			{
				notifyDeath(false);
			}
			lastTarget.clear();
		}
	}

	public void onGameMessage(String message)
	{
		if (message.equals(DOOM_MESSAGE))
		{
			// Doom kills you without reaching 0 HP, so there's no ActorDeath
			Player player = client.getLocalPlayer();
			if (config.includeDeaths() && player != null && client.getBoostedSkillLevel(Skill.HITPOINTS) > 0
				&& WorldUtils.getLocation(client, player).getRegionID() == WorldUtils.FORTIS_REGION)
			{
				notifyDeath(true);
			}
		}
		else if (message.contains(TOA_WIPE_MESSAGE) && wipeNotAlreadySent())
		{
			notifyDeath(true);
		}
	}

	public void onScriptPreFired(ScriptPreFired event)
	{
		if (event.getScriptId() != TOB_HUD_PORTAL_SCRIPT || event.getScriptEvent() == null)
		{
			return;
		}

		Object[] args = event.getScriptEvent().getArguments();
		if (args != null && args.length > 1 && args[1] instanceof String
			&& ((String) args[1]).contains(TOB_WIPE_MESSAGE) && wipeNotAlreadySent())
		{
			notifyDeath(true);
		}
	}

	public void onInteractingChanged(InteractingChanged event)
	{
		if (event.getSource() != client.getLocalPlayer())
		{
			return;
		}

		Actor target = event.getTarget();
		boolean accepted = target != null && target.getCombatLevel() > 0;
		if (accepted)
		{
			lastTarget = new WeakReference<>(target);
		}

		// Running from a fight still counts as recent, so the window starts when you disengage
		if (accepted || (target == null && targetingLast))
		{
			lastTargetTick = client.getTickCount();
		}
		targetingLast = accepted;
	}

	public void onProjectileMoved(ProjectileMoved event)
	{
		Projectile projectile = event.getProjectile();
		if (projectile.getTargetActor() != client.getLocalPlayer())
		{
			return;
		}

		Incoming known = incoming.get(projectile);
		// Already landed and claimed by a hitsplat
		if (known == null && projectile.getEndCycle() <= client.getGameCycle())
		{
			return;
		}

		Actor source = known != null ? known.getSource().get() : shooter(projectile);
		if (source == null)
		{
			return;
		}

		int now = client.getGameCycle();
		incoming.values().removeIf(hit -> hit.getEndCycle() < now - LANDING_WINDOW_CYCLES);
		incoming.put(projectile, new Incoming(new WeakReference<>(source), projectile.getEndCycle()));
	}

	public void onAnimationChanged(AnimationChanged event)
	{
		Actor actor = event.getActor();
		Player me = client.getLocalPlayer();
		if (!(actor instanceof NPC) || me == null || actor.getAnimation() == -1 || actor.getInteracting() != me
			|| !isCombatNpc((NPC) actor))
		{
			return;
		}

		int now = client.getGameCycle();
		attackStarts.values().removeIf(cycle -> cycle < now - MELEE_WINDOW_CYCLES);
		attackStarts.put((NPC) actor, now);
	}

	public void onHitsplatApplied(HitsplatApplied event)
	{
		Player me = client.getLocalPlayer();
		Hitsplat hitsplat = event.getHitsplat();
		if (me != null && event.getActor() == me && ATTACK_HITSPLATS.contains(hitsplat.getHitsplatType()))
		{
			pendingHits.add(new Hit(client.getGameCycle(), hitsplat.getAmount()));
		}
	}

	private void attribute(Player me, Hit hit)
	{
		Actor source = projectileSource(hit.getCycle());
		if (source == null)
		{
			source = meleeSource(me, hit.getCycle());
		}

		if (hit.getAmount() > 0)
		{
			lastHitSource = new WeakReference<>(source);
			lastHitCycle = hit.getCycle();
		}
	}

	// Taking the projectile out stops a blocked hit's projectile from claiming the next hit too
	private Actor projectileSource(int hitCycle)
	{
		Map.Entry<Projectile, Incoming> landed = incoming.entrySet().stream()
			.filter(e -> e.getValue().getEndCycle() <= hitCycle && e.getValue().getEndCycle() >= hitCycle - LANDING_WINDOW_CYCLES)
			.max(Comparator.comparingInt(e -> e.getValue().getEndCycle()))
			.orElse(null);
		if (landed == null)
		{
			return null;
		}

		incoming.remove(landed.getKey());
		return landed.getValue().getSource().get();
	}

	private Actor meleeSource(Player me, int hitCycle)
	{
		WorldPoint at = me.getWorldLocation();
		return attackStarts.entrySet().stream()
			.filter(e -> e.getValue() >= hitCycle - MELEE_WINDOW_CYCLES)
			.map(Map.Entry::getKey)
			.filter(npc -> npc.getInteracting() == me && npc.getWorldArea().distanceTo2D(at) <= 1)
			.min(Comparator.<NPC>comparingInt(npc -> npc.getWorldArea().distanceTo2D(at))
				.thenComparing(npc -> attackStarts.get(npc), Comparator.reverseOrder()))
			.orElse(null);
	}

	// With safe deaths on, or on a hardcore, the ActorDeath in the raid was already posted
	private boolean wipeNotAlreadySent()
	{
		return config.includeDeaths() && config.ignoreSafeDeaths() && !WorldUtils.isHardcore(client);
	}

	private void notifyDeath(boolean alwaysDangerous)
	{
		Player player = client.getLocalPlayer();
		if (player == null)
		{
			return;
		}

		int regionId = WorldUtils.getLocation(client, player).getRegionID();
		if (WildcardList.parse(config.deathIgnoredRegions()).matches(String.valueOf(regionId)))
		{
			return;
		}

		if (!alwaysDangerous && config.ignoreSafeDeaths() && WorldUtils.getDangerLevel(client, regionId) == DangerLevel.SAFE)
		{
			return;
		}

		Actor killer = findKiller(player);
		String killerName = killer == null ? "" : sanitize(killer.getName());

		String template = config.deathMessage();
		if (!killerName.isEmpty())
		{
			template = killer instanceof Player ? config.deathPvpMessage() : config.deathNpcMessage();
		}

		send(NotificationType.DEATH, template, Collections.singletonMap("killer", killerName), config.sendDeathScreenshot());
	}

	private Actor findKiller(Player player)
	{
		Actor hitter = lastHitSource.get();
		if (hitter != null && client.getGameCycle() - lastHitCycle <= LANDING_WINDOW_CYCLES && canBeKiller(hitter))
		{
			return hitter;
		}

		Actor target = lastTarget.get();
		if (isLastTargetKiller(player, target))
		{
			return target;
		}

		if (WorldUtils.canBePked(client))
		{
			Actor pker = closestAttacker(player, client.getTopLevelWorldView().players().stream().filter(DeathNotifier::isHostile));
			if (pker != null)
			{
				return pker;
			}
		}

		return closestAttacker(player, client.getTopLevelWorldView().npcs().stream().filter(DeathNotifier::isCombatNpc));
	}

	// getSourceActor comes back null for NPC attacks, so take whoever stands where it was fired from
	private Actor shooter(Projectile projectile)
	{
		Actor source = projectile.getSourceActor();
		WorldPoint from = projectile.getSourcePoint();
		if (source != null || from == null)
		{
			return source;
		}

		Player me = client.getLocalPlayer();
		Stream<Actor> candidates = client.getTopLevelWorldView().npcs().stream()
			.filter(DeathNotifier::isCombatNpc)
			.map(Actor.class::cast);
		if (WorldUtils.canBePked(client))
		{
			candidates = Stream.concat(candidates, client.getTopLevelWorldView().players().stream()
				.filter(p -> p != me && isHostile(p)));
		}

		Comparator<Actor> nearest = Comparator.comparingInt(a -> a.getWorldArea().distanceTo2D(from));
		return candidates
			.filter(a -> a.getWorldArea().distanceTo2D(from) <= 1)
			.min(nearest.thenComparing(a -> a.getInteracting() != me))
			.orElse(null);
	}

	private boolean canBeKiller(Actor actor)
	{
		if (actor instanceof NPC)
		{
			return isCombatNpc((NPC) actor);
		}
		return actor instanceof Player && WorldUtils.canBePked(client) && isHostile((Player) actor);
	}

	private boolean isLastTargetKiller(Player player, Actor target)
	{
		if (target == null || target.isDead() || target.getInteracting() != player)
		{
			return false;
		}

		// InteractingChanged doesn't fire during a long fight, so still targeting it counts as recent
		if (player.getInteracting() != target && client.getTickCount() - lastTargetTick > KILLER_WINDOW_TICKS)
		{
			return false;
		}

		return !(target instanceof Player) || (WorldUtils.canBePked(client) && isHostile((Player) target));
	}

	private static Actor closestAttacker(Player player, Stream<? extends Actor> candidates)
	{
		Comparator<Actor> nearest = Comparator.comparingInt(a -> a.getLocalLocation().distanceTo(player.getLocalLocation()));
		return candidates
			.filter(a -> a.getInteracting() == player && !a.isDead())
			.min(nearest.thenComparing(Actor::getCombatLevel, Comparator.reverseOrder()))
			.orElse(null);
	}

	// Friends following you also show up as interacting
	private static boolean isHostile(Player other)
	{
		return !other.isFriend() && !other.isClanMember() && !other.isFriendsChatMember();
	}

	private static boolean isCombatNpc(NPC npc)
	{
		NPCComposition composition = npc.getTransformedComposition();
		return composition != null && composition.isInteractible() && !composition.isFollower() && composition.getCombatLevel() > 0;
	}

	@Value
	private static class Incoming
	{
		WeakReference<Actor> source;
		int endCycle;
	}

	@Value
	private static class Hit
	{
		int cycle;
		int amount;
	}
}
