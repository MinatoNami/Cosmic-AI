package agents.mind;

import agents.Mind;
import agents.memory.Belief;
import agents.world.Crossings;
import agents.world.KnownWorld;
import agents.world.Places;
import agents.world.QuestBoard;
import agents.world.WorldModel;
import agents.world.Yields;

import java.awt.Point;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Random;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Fixed rules, no model, no reasoning.
 *
 * This exists to be the control. When an LLM policy runs later, the only way to say whether
 * it helped is to have something to compare it against on the same map, and that something
 * has to be simple enough that nobody suspects it of being clever. It also keeps agents
 * alive when the model is unreachable, and it costs nothing to run for hours.
 *
 * The rules are a priority ladder, roughly what a bored player does: pick up what is at your
 * feet, hit what is in front of you, bother an NPC now and then, take a door if there is
 * nothing else, otherwise wander. Note what it does <em>not</em> do - it has no notion that
 * monsters are worth killing, that one map is better than another, or what a quest is for.
 * It attacks what is near because it is near, and starts a quest because the marker is there.
 *
 * A {@link Disposition} scales the ladder's thresholds, so a population diverges instead of
 * walking in step.
 */
public class ReflexPolicy implements Policy {
    private static final int MELEE_RANGE = 60;

    /**
     * How many stretches of patience an agent will spend in one map before leaving whatever
     * else is going on. A hard ceiling rather than another judgement call: somewhere has to
     * say "you have seen this place" or a successful agent never sees anywhere else.
     */
    private static final int LIFETIMES_BEFORE_MOVING_ON = 2;
    private static final int PORTAL_RANGE = 40;

    /**
     * Standing at a portal: level with it, and below it by no more than a portal floats.
     *
     * Portals are drawn above the floor - Thieves' Hideout's "tutorial" sits 46px up - and
     * measuring straight-line distance from the agent's feet meant one could never be reached.
     * Agent1 stood under it for hours, 46px away, waiting to be within 40.
     */
    static boolean atPortal(java.awt.Point self, java.awt.Point portal) {
        return Math.abs(portal.x - self.x) < PORTAL_RANGE
                && self.y - portal.y < PORTAL_FLOATS && portal.y - self.y < PORTAL_RANGE;
    }

    /**
     * Standing at a portal, or at the foot of the ladder or rope it hangs on.
     *
     * Sleepy Dungeon II's way on to III hangs halfway up a ladder, 200px over the floor.
     * The route to it ended on the floor beneath, which was never at it, so Agent3 stood at
     * the foot of that ladder 846 times over and stalled in the map for an hour at a time.
     * The server lets a portal be entered from well over that distance.
     */
    static boolean atPortal(int mapId, java.awt.Point self, java.awt.Point portal) {
        if (atPortal(self, portal)) {
            return true;
        }
        if (self.distance(portal) >= SERVER_PORTAL_REACH) {
            return false;
        }
        return agents.world.MapGeometry.climbsIn(mapId).stream().anyMatch(climb ->
                Math.abs(climb.x() - portal.x) < PORTAL_RANGE
                        && portal.y >= climb.top() - PORTAL_RANGE && portal.y <= climb.bottom()
                        && Math.abs(climb.x() - self.x) < PORTAL_RANGE
                        && self.y >= climb.bottom() && self.y - climb.bottom() < PORTAL_FLOATS);
    }

    /** How far above the floor under it a portal is drawn, at most. */
    private static final int PORTAL_FLOATS = 80;
    /** Well inside the server's own limit for entering a portal, about 632px. */
    private static final int SERVER_PORTAL_REACH = 500;
    private static final int WANDER_STEP = 80;

    /**
     * Where a wander is heading, kept until it gets there.
     *
     * A fresh random point either side of the agent on every decision made an idle agent
     * shuffle: 951 of one agent's thousand direction reversals were one wander followed by
     * another. A person wandering picks somewhere and walks to it.
     */
    private Point wanderingTo;
    private int wanderingSince;
    private int wanderDirection = 1;

    /** How far off along the floor a wander aims, and how long it is given to get there. */
    private static final int WANDER_MIN = 200;
    private static final int WANDER_MAX = 600;
    private static final int WANDER_PATIENCE = 30;
    private static final int NPC_RANGE = 60;

    private final Random random;
    private final Disposition disposition;

    /**
     * NPCs already spoken to that had nothing on offer.
     *
     * Saying hello twice is saying hello once too many. Without this, talking kept winning in
     * a town - neglect lifts any option by up to 1.5, so an agent that had greeted everybody
     * greeted them all again rather than walk east, and three maps from Southperry it stood in
     * Amherst having forty conversations in three minutes.
     */
    private final Map<Integer, Integer> greetedAt = new HashMap<>();

    /** When each shopkeeper was last walked up to, so one that did not open is not pestered. */
    private final Map<Integer, Integer> shopTriedAt = new HashMap<>();

    /** Where a shopkeeper stands, when the agent needs one and none is in sight; see Places. */
    private Set<String> shopMaps = Set.of();

    /**
     * How long an agent will take "nothing to say" for an answer.
     *
     * Not forever, which is what a plain set of greeted NPCs amounted to. What an NPC offers
     * changes: the one who will ferry you off Maple Island has nothing for you until you have
     * finished enough else, and an agent that crossed it off the first time it said hello
     * would never learn otherwise. Long enough to stop it pestering the same NPC every few
     * seconds, short enough that a morning's progress gets a fresh hearing.
     */
    private static final int WORTH_ANOTHER_ASK = 600;

    /**
     * Greetings sent and not yet answered, by NPC type, against the decision each went out on,
     * and how many times each NPC has said nothing at all.
     *
     * Some NPCs never answer - the server has no script for them and logs "not coded" - so no
     * conversation is ever recorded and they stay strangers for ever: a reason to travel to
     * their map, and a reason to say hello again on arrival. One agent greeted the three
     * people in one map eighty-three times between them without a word back. The silence is
     * something the agent can observe for itself, so it does.
     */
    private final Map<Integer, Integer> greetingSentAt = new HashMap<>();
    private final Map<Integer, Integer> silences = new HashMap<>();
    /** Where each greeting still waiting for an answer was made. */
    private final Map<Integer, Integer> greetingMapOf = new HashMap<>();

    /**
     * The Door of Dimension's silence, kept with the map it was found silent in.
     *
     * <p>One NPC id stands in five maps, one door per job family, and each opens only for its
     * own family. A Warrior's door says nothing to a Thief, which is right; written down as
     * "does not answer", gossiped and inherited, it told every agent that every door was shut.
     * Agent2, a Bandit with the test set, went back to its instructor thirteen times and never
     * once reached the clone. So this is only ever first-hand, never told or passed on, and
     * only counts in the map of the agent's own door.
     */
    static final String DOOR_SILENT_IN = "door_silent_in";

    /** Decisions to wait for a dialogue window before calling a greeting unanswered. */
    private static final int ANSWER_WITHIN = 15;

    /**
     * Unanswered greetings before concluding somebody does not answer. More than one, in case
     * the first went unheard; not many more, because greetings to one NPC are six hundred
     * decisions apart and every one in between is a trip made for nothing.
     */
    private static final int SILENT_AFTER = 2;

    /** Quests already started, so a refusal is not retried forever. */
    private final Set<Integer> questsTried = new HashSet<>();

    /**
     * When each quest was last offered back, so an agent keeps trying without pestering.
     * Unlike starting, handing in is worth retrying: the reason it failed a minute ago is
     * usually that the thing it needed had not happened yet.
     */
    private final Map<Integer, Integer> lastHandIn = new HashMap<>();
    private static final int HAND_IN_COOLDOWN = 60;

    private int decisionsSinceTalk;
    private int decisionsMade;
    private int decisionsHere;
    private int lastMapId = -1;

    /**
     * Decisions since anything went right, which is how an agent notices it has outstayed a
     * place.
     *
     * Progress is finding something out - a level, a map never stood in, a door, a monster, a
     * person, a quest moving on; {@link Mind#novelties()} says exactly what counts. It used to
     * be a level or any change of map, which missed both ways an agent actually got stuck: a
     * fighter at level 23 levels too slowly to ever look stale while learning nothing, and an
     * agent bouncing between two maps reset the count on every bounce and so never did either.
     */
    private int decisionsSinceProgress;
    private long lastNovelties = -1;

    /** Whether the last decision was made feeling stuck. Read by whoever wants to step in. */
    private boolean stale;

    /**
     * How many stretches of patience a quest holds an agent in place for.
     *
     * An agent holding a quest has no idea what it asked for, and staying is likelier to
     * advance it than leaving - so some extra patience. It used to be unlimited, and a quest
     * that was never going to be finished held a fighter in one field for hours.
     */
    private static final int QUEST_PATIENCE = 3;

    /**
     * Decisions spent in a row on loot and monsters.
     *
     * The measure of how long an agent has had its head down. Reset by doing anything else,
     * which is the point: one look up is enough to reach an NPC, a quest or a door, and then
     * it is free to go back to what it was doing.
     */
    private int headDownFor;

    /**
     * Decisions left in which the agent will ignore loot and monsters.
     *
     * A single decision's worth of looking up achieved nothing, and the measurement said so:
     * the share of decisions spent fighting and looting went from 88% to 87%. Walking to an
     * NPC or a door takes many decisions, so one glance produced one orphaned step towards a
     * door the agent then spent another thirty decisions forgetting about. Looking up has to
     * last long enough to finish the errand.
     */
    private int lookingUpFor;

    /**
     * How much being neglected counts for.
     *
     * Has to be able to out-argue a good option at close range, or a neglected one never wins
     * and this is a ladder again with extra arithmetic. An agent standing on a monster scores
     * about 1.1 for fighting; a door nobody has taken for an attention span scores its own
     * appeal plus this.
     */
    private static final double NEGLECT_MATTERS = 1.5;

    /**
     * Added to the door already being walked to.
     *
     * Has to outlast a distraction, not merely outweigh a calm one. Neglect can lift any
     * option by 1.5, so at 0.4 a half-finished walk to a door lost to whatever the agent had
     * not done lately, every time: it would set off, stop to talk, set off again, and never
     * arrive. A journey that cannot survive one distraction is not a journey.
     *
     * Three separate versions of this bug have now cost a night between them - 199 MoveTos
     * without leaving the starting town, a door abandoned every six decisions, and this.
     */
    private static final double COMMITTED = 1.2;

    /** There is always something to do, even if it is only walking about. */
    private static final double WANDERING_IS_BETTER_THAN_NOTHING = 0.05;


    /** Enough that something at your feet outranks a fight, whatever your disposition. */
    private static final double UNDERFOOT = 0.8;

    /** When each kind of thing was last done, for working out what is being neglected. */
    private final Map<String, Integer> lastChosenAt = new HashMap<>();

    /** Decisions for which something has been urged, by kind. See {@link #urge}. */
    private final Map<String, Integer> urgedFor = new HashMap<>();

    /**
     * How much an intention is worth against what is in front of the agent.
     *
     * Enough to change what it does, not enough to make it ignore a monster hitting it. An
     * intention is a lean, not an order.
     */
    private static final double URGED = 0.3;

    /**
     * How much an NPC's unfinished business is worth against the pull of whatever is in
     * front of the agent right now.
     *
     * Enough to get it walking to the door while there are still monsters about, not enough
     * to walk past a monster hitting it. Being owed a conversation is a strong reason to
     * travel and a weak reason to ignore your own health.
     */
    private static final double ERRAND = 0.6;

    /**
     * The door just walked through, held until the next map arrives so the agent can find out
     * where it went.
     *
     * A portal tells you its name and nothing else - the client is not told where one leads,
     * which is why the prompt says "you do not know where it goes". Taking one and seeing
     * where you end up is the only way to find out, and it is worth writing down.
     */
    /**
     * Doors walked into and not yet judged, against the decision each was tried on.
     *
     * A single slot lost every verdict but the last: the agent retried about every six
     * decisions and waited twelve before judging, so each attempt overwrote the pending one
     * and fifty-four tries produced a single conclusion. One entry per door instead.
     */
    private final Map<String, Integer> doorsAwaitingVerdict = new HashMap<>();

    @Override
    public void didNotEnter(String portalName, int mapId) {
        doorsAwaitingVerdict.remove(portalRef(mapId, portalName));
    }

    /**
     * How long to wait for a door to do something before concluding it does not.
     *
     * Generous: a map change is several packets and the agent decides every 600ms.
     */
    private static final int DOOR_SHOULD_HAVE_WORKED = 12;

    /**
     * The portal currently being walked to.
     *
     * Without this the policy re-decided every tick, took one step towards a door and then
     * wandered off again, so in a two-minute run it never reached one - 199 decisions, all
     * of them MoveTo, and the agent never left the starting town. Committing to a
     * destination until it is reached is the difference between wandering and going
     * somewhere.
     */
    private WorldModel.PortalTarget committedPortal;

    /**
     * The door currently in mind, chosen once and kept.
     *
     * Separate from {@link #committedPortal}, because picking a candidate and setting off for
     * one are different things - and conflating them has now cost an evening twice over.
     * Committing while merely scoring gave the door a bonus on an agent's first ever decision.
     * Not remembering the candidate at all re-rolled it whenever some other option won a
     * decision, so an agent in Amherst, which has three unopened doors, spent four minutes
     * walking a few steps towards one, then a few towards another, and arrived at none.
     */
    private WorldModel.PortalTarget doorInMind;

    /** Which tier of chooseDoor produced the candidate, for the trace. */
    private String whyThisDoor = "";

    /**
     * Where the agent came into this map.
     *
     * The whole of its sense of direction. An agent has no map of the world and is not given
     * one, but it knows where it walked in, and the door furthest from that is the one
     * leading onward rather than back the way it came. Choosing at random among unopened
     * doors made exploring a coin flip per map: it reached Split Road of Destiny, one door
     * from Southperry, and wandered back west.
     */
    private Point arrivedAt;

    /**
     * What the agent is currently walking towards, of any kind.
     *
     * Only doors used to have commitment, so every other journey was re-argued from scratch
     * every 600ms. An agent in Amherst would set off east for a door, be out-scored halfway
     * by an NPC it owed a quest to in the west, turn round, be out-scored again, and cross
     * the same ground for four minutes without reaching either. Watching it from inside the
     * map is unmistakable: 1305, 1356, then 1281, 1206, 1131, 1056, 981, 906.
     *
     * Three door-shaped versions of this bug have been fixed tonight. This is the shape they
     * all had: whatever you have started has to be worth more than whatever you have not.
     */
    private String journeyKind;
    private Point journeyTo;

    /** The closest the agent has got to {@link #journeyTo}, and how long since it improved. */
    private double closestApproach = Double.MAX_VALUE;
    private int stalledQuarters;
    private Point lastSeenAt;

    /**
     * Places the agent set off for, failed to reach, and is leaving alone for now.
     *
     * Keyed by a coarse grid rather than an exact point, because the thing that was
     * unreachable is the ledge, not the pixel - and a monster standing on it drifts a few
     * pixels every second. Cleared on leaving a map, where the coordinates mean nothing.
     */
    private final Map<String, Integer> gaveUpOn = new HashMap<>();

    /**
     * An NPC that told this agent what it needed first, and the map it was standing in.
     *
     * The agent was already writing these down - an NPC that says "come back when you are
     * level six and have a hundred and fifty mesos" produces a {@code wants_first} belief -
     * and then nothing whatsoever read them. So it heard the one instruction that leads off
     * the island, recorded it faithfully, walked away and never went back.
     *
     * Holding the errand is the other half: once the agent can pay what was asked, the map
     * that NPC was in stops being just another map and becomes somewhere it is going.
     */
    private String errandMap;
    private int errandNpc = -1;

    /** Where the errand it holds is, for tests. */
    String errandMap() {
        return errandMap;
    }

    /**
     * The map the agent is on its way to, which it keeps heading for until it gets there.
     *
     * Chosen once from {@link Places} and held across maps, rather than re-derived in every
     * room from whichever rule happened to have something to say there - which is how an
     * agent went Southperry, Split Road, Southperry four hundred times in five minutes, each
     * leg a sensible answer to a different question.
     */
    private String destination;
    private String destinationWhy;
    private boolean destinationFromModel;
    private int destinationSince;

    /** Maps the agent reached as a destination, against the decision it arrived. */
    private final Map<String, Integer> reachedAsDestination = new HashMap<>();

    /**
     * How long a destination is worth pursuing before concluding the way there does not work.
     * Long, because a destination four maps off is a lot of walking; the map changes along the
     * way are what show it is going somewhere.
     */
    private static final int DESTINATION_PATIENCE = 900;

    /**
     * How long a place stays less attractive after the agent went there for something. Long
     * enough that the trip back is not the next thing it does, short enough that a town it
     * will need again is not written off.
     */
    private static final int JUST_BEEN_FOR = 1500;

    public ReflexPolicy(Random random) {
        this(random, Disposition.WANDERER);
    }

    public ReflexPolicy(Random random, Disposition disposition) {
        this.random = random;
        this.disposition = disposition;
    }

    public Disposition disposition() {
        return disposition;
    }

    /** Nowhere new on foot and nothing to hunt, for long enough to call the agent stranded. */
    private boolean strandedHere;

    /**
     * Whether nothing unexplored can be reached on foot from here: no door anywhere it can walk
     * to that it has not opened. Asked now and then rather than every decision, since it walks
     * the whole known map. Happyville has doors - into its own houses - so "no door worth
     * trying" was never true there; "nowhere new to walk to" is.
     */
    private boolean nothingNewOnFoot(Mind mind, WorldModel world) {
        if (decisionsMade - checkedOnFootAt >= RECHECK_ON_FOOT || checkedOnFootIn != world.mapId()) {
            checkedOnFootAt = decisionsMade;
            checkedOnFootIn = world.mapId();
            KnownWorld known = knownWorld(mind);
            String here = KnownWorld.mapRef(world.mapId());
            // Nothing unopened, and nothing to hunt anywhere it can walk to. A town with fields
            // next door is not stranding anybody, however well it is known.
            onFootIsSpent = known.routeToNearestFrontier(here).isEmpty()
                    && known.reachableFrom(here, Set.of()).keySet().stream().noneMatch(known::huntingIn);
        }
        return onFootIsSpent;
    }

    private int checkedOnFootAt = Integer.MIN_VALUE / 2;
    private int checkedOnFootIn = -1;
    private boolean onFootIsSpent;
    private static final int RECHECK_ON_FOOT = 50;

    /** Decisions with nowhere new on foot and nothing to hunt before the agent is stranded. */
    private static final int STRANDED_AFTER = 100;

    /** How soon a stranded agent asks the same people again. */
    private static final int STRANDED_ASK = 60;

    /**
     * How long before somebody already spoken to is worth asking again.
     *
     * Normally long, so as not to pester. But somewhere with no working door and nothing to
     * hunt, the people are the only way on - Happyville is left by asking one NPC - and an
     * agent that had heard them all once wandered there for hours, waiting out a cooldown
     * meant for places with something else to do.
     */
    private int askAgainAfter() {
        return strandedHere ? STRANDED_ASK : WORTH_ANOTHER_ASK;
    }

    /** A shop it needs, an errand, or somewhere it was sent: a trip it has to make. */
    private boolean somewhereToBe() {
        return !shopMaps.isEmpty() || errandMap != null || sentMap != null;
    }

    /**
     * Whether somebody has named a price it cannot pay yet, and nothing else they asked for
     * stands in the way. Agent0 had been to Southperry thirty-one times with sixteen mesos to
     * Shanks's hundred and fifty, and as a wanderer barely fought: nothing made earning the
     * fare worth more than another walk round the island.
     */
    private boolean shortOfMoney;

    /** A beginner without the stats yet for any calling that suits it, or a first job short of the second. */
    private boolean shortOfStats;
    private static final int SECOND_JOB_AT = 30;

    /** What talking to somebody new is worth, as a share, while levels are what it needs. */
    private static final double LEVELLING_TALK = 0.3;

    /** What somewhere new is worth as a reason to travel, as a share, while levelling. */
    private static final double LEVELLING_EXPLORE = 0.15;

    /** Strangers as a reason to travel while levelling: many of them have quests to give. */
    private static final double LEVELLING_STRANGERS = 0.3;

    /**
     * Somebody worth hearing again, when levelling has stalled on foot: the people who offered
     * something and were turned down are where the way on is. All four agents had spoken to
     * the man selling passage to Orbis and the woman taking tickets, and none had gone back.
     */
    private static final double STALLED_TALK = 2.5;

    static boolean shortOfMoney(Mind mind, WorldModel world) {
        int mesos = world.inventory().meso();
        if (mesos < 0) {
            return false;
        }
        for (Belief belief : mind.semantic().liveBeliefs()) {
            if (!belief.predicate().equals("wants_first") || !belief.subject().startsWith("npc:")) {
                continue;
            }
            Matcher price = MESOS_ASKED.matcher(belief.object());
            if (!price.find()) {
                continue;
            }
            int asked = Integer.parseInt(price.group(1).replace(",", ""));
            if (asked > mesos && canPay(belief.object(), world.level(), asked, id -> world.inventory().count(id))) {
                return true;        // everything but the money
            }
        }
        return false;
    }

    /** How much more a hunt is worth, and how far it is followed, when the money is short. */
    private static final double SHORT_OF_MONEY = 1.5;
    private static final double MONEY_MAKES_HUNTING = 4;
    private static final int BROKE_PURSUIT = 600;
    /** How much further a chase already under way is followed than one is begun. */
    private static final double CHASE_GOES_ROUND = 1.5;

    /** Where the agent stands as of this decision, so routes start from doors it can walk to. */
    private java.awt.Point standingAt;
    private Point lastOnFloor;
    private int lastOnFloorMap;

    /** The tick the agent last walked into a door, and the tick being decided now. */
    private long lastDoorTriedAt = -1;
    private long currentTick;

    /** Episodes looked back through for a conversation since the last door. */
    private static final int RECENT_ENOUGH = 60;

    /**
     * Whether somebody spoke to the agent after it last tried a door.
     *
     * If so, a map change is theirs: NPCs move people about, and the door the agent happened
     * to be standing by did not. Blaming the door is how Happyville's st00 - a dead portal two
     * steps from the NPC who takes you home - came to "lead to Sleepywood".
     */
    static boolean movedByConversation(List<agents.memory.Episode> recent, long doorTriedAt) {
        return recent.stream().anyMatch(episode -> episode.tick() >= doorTriedAt
                && episode.observation() instanceof agents.percept.Observation.DialogueShown);
    }

    @Override
    public Decision decide(Mind mind, WorldModel world, long tick) {
        currentTick = tick;
        jobKnown = world.job();
        levelKnown = world.level();
        tickNow = tick;
        questStates = questStatesIn(mind);
        walledInBy = walledInBy(mind);
        nowTick = tick;
        shortOfMoney = shortOfMoney(mind, world);
        // Short of the stats for any calling that suits it is short of levels, and levels come
        // from hunting: a wanderer five DEX short of Bowman stayed at level 13 for two hours,
        // travelling and talking, while the levels that would have brought the DEX went unearned.
        shortOfStats = world.job() == 0 && world.level() >= 10
                && Training.shortForACalling(disposition, world).isPresent()
                // And in a first job short of the second, which comes at level 30 and only by
                // levels: a Bowman by temperament a wanderer stayed at 17 in Lith Harbor,
                // walking from one stranger to the next, while the Warrior levelled past it.
                || world.job() > 0 && world.job() % 100 == 0 && world.level() < SECOND_JOB_AT
                // And any job at all: past the first, levels are what everything waits on. A
                // Bandit at 30 spent half its time walking between towns and the rest talking,
                // six kills in three hours.
                || world.job() > 0;
        // Where it last stood on a floor: halfway up a rope there is nothing underfoot to walk
        // to a door from, and judging the way out from there found none - a Warrior climbing
        // over the ship in Nautilus Harbor towards the road out dropped its trip back to its
        // trainer at the same rung every time and went back into the ship.
        Point standing = world.selfPosition();
        // Not in water, where there is no floor to have last stood on and none needed.
        if (standing != null && !agents.world.MapGeometry.groundIn(world.mapId()).isEmpty()
                && !agents.world.MapGeometry.isSwim(world.mapId())) {
            if (agents.world.Navigator.floorHeight(world.mapId(), standing).isPresent()) {
                lastOnFloor = standing;
                lastOnFloorMap = world.mapId();
            } else if (lastOnFloor != null && lastOnFloorMap == world.mapId()) {
                standing = lastOnFloor;
            }
        }
        standingAt = standing;
        measureYield(mind, world, tick);
        knowRates(mind, KnownWorld.mapRef(world.mapId()), world.level(), world.stat("EXP"));
        travelOrder = travelOrder(mind, world.mapId());
        passageNpcs = travelOrder == null ? Set.of() : mind.semantic().liveBeliefs().stream()
                .filter(b -> b.predicate().equals(OFFERS_PASSAGE)).map(b -> npcIdIn(b.subject()))
                .filter(id -> id >= 0).collect(java.util.stream.Collectors.toSet());
        if (travelOrder != null) {
            levellingStalled = true;        // told to go, it goes, however well it is levelling here
        }
        // Or held where it is because the way on cannot be reached from here: its return town,
        // when nearer where it is going, is the way round. Agent3 waited at the foot of Deep Ant
        // Tunnel I for the rope up to Sleepywood, knocked off it every ten minutes, while the
        // cave's own return scroll goes to Sleepywood.
        String heldFor = heldForTheWayTo != null && decisionsMade - heldSince > HELD_BEFORE_SCROLL ? heldForTheWayTo : null;
        // Saving a walk is worth a scroll, but not the last one, which is kept for somewhere
        // nothing walks out of: Agent3 read every one it bought to save a walk, then went
        // back to the Nautilus for more.
        boolean theLastScroll = world.inventory().count(Shopkeeping.RETURN_SCROLL) == 1;
        scrollIsQuicker = !theLastScroll && travelOrder != null && scrollSavesTheWalk(mind, world.mapId(), travelOrder)
                || !theLastScroll && heldFor != null && scrollSavesTheWalk(mind, world.mapId(), heldFor, 1)
                // Or going to and fro between two maps for good, each door it can reach leading
                // only into the other: Agent2 walked between Orbis' tunnel to the Ellinia boat and
                // the boat's pier for hours, the way back to the station out of reach from where
                // it came in. The return scroll goes to Orbis.
                || bouncedFor >= BOUNCES_BEFORE_SCROLL && decisionsMade - scrollReadAt >= SCROLL_AGAIN
                   && agents.world.MapGeometry.returnTownOf(world.mapId()) > 0;
        boolean wasStranded = strandedHere;
        // Not while being carried: the room before takeoff has nothing to hunt and no way out
        // on foot, and writing it off as nothing to do had whoever sold the passage refused for
        // good, as going nowhere worth going.
        strandedHere = !riding && world.monsterCount() == 0 && decisionsHere > STRANDED_AFTER
                && nothingNewOnFoot(mind, world);
        if (strandedHere && !wasStranded) {
            // Worth remembering, and passing on: whoever offers to bring an agent here is
            // offering it nothing.
            mind.infer(KnownWorld.mapRef(world.mapId()), "nothing_to_do", "true", tick);
        }
        // A door that did nothing is worth knowing about. An agent found two in Amherst -
        // tuto00 and in00, a tutorial portal and a shop entrance - walked into them
        // thirty-six times in three minutes and never moved an inch. Each failure left it in
        // the same map, so the map went on wearing out, so the door scored higher, so it tried
        // again. Noticing costs one comparison and breaks the loop.
        // But not before seeing whether it has moved: a door tried while somebody was still
        // talking works only once they stop, and the Magic Library's way out was written off
        // on the first decision in Ellinia - it had been waiting long enough by then - so the
        // library looked like a dead end, and a Magician with the letter for its instructor
        // wandered there for good.
        boolean movedSince = world.mapId() != lastMapId;
        if (!movedSince) {
            for (var awaiting = doorsAwaitingVerdict.entrySet().iterator(); awaiting.hasNext(); ) {
                var door = awaiting.next();
                if (decisionsMade - door.getValue() > DOOR_SHOULD_HAVE_WORKED) {
                    mind.infer(door.getKey(), "leads_to", NOWHERE, tick);
                    awaiting.remove();
                }
            }
        }

        if (movedSince) {
            if (!doorsAwaitingVerdict.isEmpty() && lastMapId >= 0
                    && !movedByConversation(mind.episodic().recent(RECENT_ENOUGH), lastDoorTriedAt)) {
                // Whichever door was tried most recently is the one that worked; the rest were
                // tried from a map we are no longer in and can never be judged now.
                String worked = doorsAwaitingVerdict.entrySet().stream()
                        .max(Map.Entry.comparingByValue()).orElseThrow().getKey();
                mind.infer(worked, "leads_to", "map:" + world.mapId(), tick);
            }
            doorsAwaitingVerdict.clear();
            cameFrom = lastMapId >= 0 ? KnownWorld.mapRef(lastMapId) : null;
            lastMapId = world.mapId();
            recentMaps.addLast(world.mapId());
            while (recentMaps.size() > 6) {
                recentMaps.removeFirst();
            }
            if (bouncing()) {
                // Whatever was drawing it back and forth is not getting it anywhere - unless the
                // way on from here does not go back. Orbis Station's only door leads back into
                // Orbis, and the way on is the usher's ride, the ticket from the booth first:
                // dropping the destination there left the door back as the only thing to do,
                // and Agent2, a Bandit at 101 owed its third job across the sea, crossed between
                // Orbis and the station and wandered Orbis for hours, never once asking for a
                // ticket.
                if (destination == null || wayOnGoesBack(mind, KnownWorld.mapRef(world.mapId()), destination)) {
                    destination = null;
                    destinationFromModel = false;
                }
                bouncedFor++;
            } else {
                bouncedFor = 0;
            }
            decisionsHere = 0;
            ridesAskedHere.clear();     // a ride that went somewhere was given
            rideWalks.clear();
            wanderingTo = null;         // somewhere in the last map means nothing here
            String arrivedIn = KnownWorld.mapRef(world.mapId());
            if (arrivedIn.equals(destination)) {
                reachedAsDestination.put(arrivedIn, decisionsMade);
                destination = null;
            }
            committedPortal = null;     // the old map's doors are gone
            doorInMind = null;
            journeyKind = null;         // and nothing here is where we were going
            gaveUpOn.clear();           // and nowhere here is somewhere we failed to reach
            chasingSince = -1;          // and every monster here is new
            chaseGivenUpAt = Integer.MIN_VALUE / 2;
            boxHits.clear();            // and every box here is new
            rideWanted = -1;            // and whoever it meant to ask is behind it
            rideTo = null;
            arrivedAt = world.selfPosition();
            // Write down which doors this place has. Noticing the exits of the room you are
            // standing in is looking, not deduction - and it is the one thing that lets an
            // agent realise, from two maps away, that it left one of them unopened. Without
            // it the frontier is invisible the moment you walk out.
            for (WorldModel.PortalTarget door : world.portals()) {
                mind.saw(KnownWorld.mapRef(world.mapId()), "has_door", door.name(), tick);
            }
        }
        decisionsHere++;
        decisionsMade++;
        watchTheJourney(world.selfPosition());

        if (mind.novelties() != lastNovelties) {
            lastNovelties = mind.novelties();
            decisionsSinceProgress = 0;
        } else {
            decisionsSinceProgress++;
        }

        takeStockOfWhatIsOwed(mind, world, tick);
        listenForAnswers(mind, tick);

        Set<Integer> unfinished = startedQuests(mind);
        waitingOnUs = waitingOn(mind);

        // Stopped finding anything out. A quest buys more patience, not an exemption.
        stale = decisionsSinceProgress
                > disposition.patience() * (unfinished.isEmpty() ? 1 : QUEST_PATIENCE);

        List<String> consulted = mind.recall("map monster danger", tick, 3)
                .stream().map(Belief::ref).toList();
        Point self = world.selfPosition();

        List<Choice> choices = new ArrayList<>();
        lootNearby(choices, world, self, tick);
        somethingToBreak(choices, world, self, unfinished);
        somethingToFight(choices, world, self);
        unfinishedBusiness(choices, world, self, unfinished);
        someoneToTalkTo(choices, world, mind, self);
        somewhereToSell(choices, world, mind, self, tick);
        Map<String, Integer> deaths = deathsNearLevel(mind, world.level());
        deathsHere = deaths.getOrDefault(KnownWorld.mapRef(world.mapId()), 0);
        Set<String> grounds = new HashSet<>();
        deaths.forEach((map, died) -> {
            if (died >= Places.KILLING_GROUND && !map.equals(KnownWorld.mapRef(world.mapId()))) {
                grounds.add(map);
            }
        });
        killingGrounds = grounds;
        rethinkAfterDying(deaths);
        awayOutOfHere(choices, world, mind, self, stale);
        choices.add(new Choice("wander", new Intent.MoveTo(wanderTarget(world, self)),
                "wander", WANDERING_IS_BETTER_THAN_NOTHING, null));
        backOffWhenHurt(choices, world, self);

        ageUrges();

        // Somewhere the agent has just failed to reach is not a candidate, however well it
        // scores. Without this the give-up is undone on the very next decision: the ledge is
        // still the nearest NPC, it still wins, and the agent sets off for it again.
        List<Choice> reachable = choices.stream()
                .filter(choice -> !(choice.intent() instanceof Intent.MoveTo going)
                        || !outOfMind(going.destination()))
                .toList();
        Choice best = (reachable.isEmpty() ? choices : reachable).stream()
                .max(Comparator.comparingDouble(Choice::score)).orElseThrow();
        lastChosenAt.put(best.kind(), decisionsMade);
        if (!riding) {
            noticeTooHard(mind, world, best.kind(), tick);
        }
        if (best.onChosen() != null) {
            best.onChosen().run();
        }
        return new Decision(best.intent(), best.goal(), consulted, roadsNotTaken(choices, best));
    }

    /**
     * One thing the agent could do now, and how much it wants to.
     *
     * @param kind     what sort of thing this is, for working out what has been neglected
     * @param onChosen bookkeeping to run only if this is the one picked, so scoring an option
     *                 never has a side effect
     */
    private record Choice(String kind, Intent intent, String goal, double score, Runnable onChosen) {
    }

    /**
     * How long since the agent last did something of this kind, as a fraction of its attention
     * span, capped at one.
     *
     * This is what makes starvation impossible rather than merely unlikely. The ladder this
     * replaced tried loot, then monsters, then NPCs, then doors and stopped at the first match,
     * so the top two starved the rest whenever there was anything to hit - and they fed each
     * other, because killing makes drops and drops outrank monsters. Eighty-eight per cent of
     * one agent's decisions went on those two rungs. Here an option nobody has taken for a
     * while simply climbs until it wins, with no timers and nothing to tune.
     */
    private double neglect(String kind) {
        int since = decisionsMade - lastChosenAt.getOrDefault(kind, 0);
        return Math.min(1.0, (double) since / Math.max(1, disposition.attentionSpan()));
    }

    /**
     * Leans the agent towards a kind of thing for a while.
     *
     * This is how something slower and more thoughtful than a reflex gets a say. A model
     * asked once every thirty decisions cannot usefully choose a single action - by the time
     * it answers, the monster it was looking at is dead - but it can say what the agent should
     * be trying to do for the next half minute, and let reflexes work out how.
     *
     * <p>It also sidesteps the trap that caught two attempts at this: one decision's worth of
     * intent achieves nothing, because an NPC or a door is many decisions away. An urge
     * outlives the decision that set it.
     */
    /** True when nothing new has been found for longer than this agent's patience. */
    public boolean isStale() {
        return stale;
    }

    /** Decisions since this agent last found something out. */
    public int decisionsSinceProgress() {
        return decisionsSinceProgress;
    }

    public void urge(String kind, int forDecisions) {
        urgedFor.merge(kind, forDecisions, Math::max);
    }

    /**
     * What is currently being urged on this kind.
     *
     * Reads only. Ageing it here would age it once per option actually scored, so an urge
     * towards fighting would outlive one towards talking purely because there were monsters
     * about - and scoring an option would have a side effect, which is the mistake that had
     * agents committing to a door on the first decision of their lives.
     */
    private double urgeFor(String kind) {
        return urgedFor.getOrDefault(kind, 0) > 0 ? URGED : 0;
    }

    /** Whether something is currently being urged on this kind, for anything that asks. */
    public boolean isUrged(String kind) {
        return urgedFor.getOrDefault(kind, 0) > 0;
    }

    /** One decision's worth of forgetting, for every intention at once. */
    private void ageUrges() {
        urgedFor.replaceAll((kind, left) -> Math.max(0, left - 1));
    }

    /**
     * What an unfinished journey towards this thing is worth.
     *
     * Keyed on where it was going as well as what kind, so a new monster does not inherit the
     * commitment earned walking towards a different one.
     */
    private double commitmentTo(String kind, Point target) {
        if (!kind.equals(journeyKind) || journeyTo == null) {
            return 0;
        }
        return journeyTo.distance(target) < SAME_ERRAND ? COMMITTED : 0;
    }

    /** Close enough to count as the same destination between one decision and the next. */
    private static final int SAME_ERRAND = 120;

    /**
     * How much closer a journey has to get before it counts as going anywhere.
     *
     * A walking step is about {@code STEP_PIXELS} wide, so a journey that is working closes
     * far more than this per decision. The bar is low on purpose: this is meant to catch a
     * journey making no progress at all, not to hurry a slow one.
     */
    private static final int GETTING_SOMEWHERE = 30;

    /**
     * How many decisions a journey may make no progress before the agent gives up on it.
     *
     * Doors have had this since the night an agent walked into the same dead tutorial portal
     * fifty-two times; nothing else did. Two agents wiped clean and set loose landed in Lith
     * Harbor, recorded all twenty-eight of its exits, tried none of them, and spent fifteen
     * minutes walking towards one NPC on a ledge they cannot climb to - hundreds of MoveTo
     * to the same point, the commitment bonus re-winning the argument every time. Deciding
     * to go somewhere has to be revocable, or the first unreachable thing an agent fancies
     * is the last decision it ever makes.
     */
    private static final int JOURNEY_SHOULD_BE_GETTING_SOMEWHERE = 15;

    /**
     * How long somewhere stays out of mind after the agent fails to reach it.
     *
     * Not forever. Unreachable usually means "not from this ledge, in this direction, with
     * what I know about walking" - and all three change. Long enough that the agent gets on
     * with something else first.
     */
    private static final int WORTH_TRYING_AGAIN = 300;

    /** Remembers a journey begun, so the next decision knows it is already under way. */
    private void settingOff(String kind, Point target) {
        // A new journey, not the same one re-confirmed. A monster drifts a few pixels every
        // decision and re-registers its journey each time; resetting the progress watch on
        // that would mean it never notices anything is wrong.
        boolean somewhereElse = !kind.equals(journeyKind) || journeyTo == null
                || journeyTo.distance(target) >= SAME_ERRAND;
        if (somewhereElse) {
            closestApproach = Double.MAX_VALUE;
            stalledQuarters = 0;
        }
        journeyKind = kind;
        journeyTo = target;
    }

    /**
     * Notices a journey that is not getting anywhere and calls it off.
     *
     * Distance to the target, against the closest the agent has ever managed. Anything else
     * - time, step count, whether the server acknowledged the move - can look like progress
     * while the agent stands still, and standing still is precisely the failure. Where it
     * was going goes out of mind afterwards, or the next decision picks it straight back up
     * and nothing has changed.
     */
    private void watchTheJourney(Point self) {
        if (journeyKind == null || journeyTo == null) {
            return;
        }
        double distance = journeyTo.distance(self);
        boolean moving = lastSeenAt != null && lastSeenAt.distance(self) >= GETTING_SOMEWHERE;
        lastSeenAt = self;
        if (distance < closestApproach - GETTING_SOMEWHERE) {
            closestApproach = distance;
            stalledQuarters = 0;
            return;
        }
        // Not closer as the crow flies is not the same as not getting there. The way from the
        // gangway of Nautilus Harbor to the road out climbs east over the ship first, and a
        // Warrior on its way to its second job gave up on it every time it was furthest east.
        // Moving along counts an eighth as much against the journey as standing still: the
        // whole way over the ship is a hundred decisions, all of them further from the door.
        stalledQuarters += moving ? 1 : 8;
        if (stalledQuarters / 8 < JOURNEY_SHOULD_BE_GETTING_SOMEWHERE) {
            return;
        }
        gaveUpOn.put(whereabouts(journeyTo), decisionsMade);
        if ("door".equals(journeyKind)) {
            doorInMind = null;          // pick a different way out next time
            committedPortal = null;
        }
        arrived();                      // stop pretending we are still on our way
    }

    /** Whether somewhere is one the agent recently failed to reach. */
    private boolean outOfMind(Point target) {
        Integer gaveUp = gaveUpOn.get(whereabouts(target));
        return gaveUp != null && decisionsMade - gaveUp < WORTH_TRYING_AGAIN;
    }

    /** A place, coarsely - near enough to the same spot is the same spot. */
    private static String whereabouts(Point where) {
        return Math.floorDiv(where.x, SAME_ERRAND) + ":" + Math.floorDiv(where.y, SAME_ERRAND);
    }

    private void hit() {
        chasingSince = -1;
        arrived();
    }

    private void chasing(Point where) {
        if (chasingSince < 0) {
            chasingSince = decisionsMade;
        }
        settingOff("fight", where);
    }

    /** When the chase under way began; -1 when there is none, and a hit ends one. */
    private int chasingSince = -1;
    private int chaseGivenUpAt = Integer.MIN_VALUE / 2;
    /** Decisions a chase may go on without a hit, and how long none is begun after. */
    private static final int CHASE_WITHOUT_A_HIT = 400;
    private static final int CHASES_REST = 1500;

    /** Arrived, or done with it either way. */
    private void arrived() {
        journeyKind = null;
        journeyTo = null;
    }

    /**
     * Anything said to an NPC voids whatever verdict a door was awaiting.
     *
     * An NPC can move you. One of them - standing a few steps from where every new character
     * appears - asks "would you like to skip the tutorials and head straight to Lith
     * Harbor?" and warps you clean off the island. An agent that had walked into a door
     * shortly before, and was still waiting to see whether it did anything, credited the
     * door with the journey: {@code portal:10000/glBmsg1 leads_to Lith Harbor}, about a
     * portal the map data gives no destination and no script, and which therefore cannot
     * move anybody at all.
     *
     * A false edge is worse than a missing one. A missing edge costs a walk to rediscover; a
     * false one is a road on the map that was never there, and everything that plans a route
     * plans along it. Declining to guess is the cheaper mistake - and it matters more now
     * that minds are inherited, because a wrong edge would be handed to every generation
     * after this one.
     */
    private void spokeToSomeone() {
        doorsAwaitingVerdict.clear();
    }

    /** 1 when standing on it, 0 at the edge of what the agent would cross for it. */
    private static double nearness(double distance, double range) {
        return distance >= range ? 0 : 1 - distance / range;
    }

    private void lootNearby(List<Choice> choices, WorldModel world, Point self, long tick) {
        // A full bag rules out everything but money until it has had time to change.
        world.nearestDropWorthTaking(tick).ifPresent(drop -> {
            double near = nearness(drop.position().distance(self), disposition.scavengeRange());
            if (near <= 0) {
                return;
            }
            // Underfoot beats everything, for anyone. Scoring greed against aggression alone
            // had a fighter step over the thing it had just knocked loose to go and hit
            // something else, which no player does: picking it up costs one decision.
            double underfoot = drop.position().distance(self) < MELEE_RANGE ? UNDERFOOT : 0;
            choices.add(new Choice("loot",
                    new Intent.PickUp(drop.objectId(), drop.position()),
                    "take what is at my feet",
                    (0.2 + disposition.greed()) * near + underfoot
                            + NEGLECT_MATTERS * neglect("loot") + urgeFor("loot"), null));
        });
    }

    /**
     * A box, a barrel, anything in the map that breaks.
     *
     * Nothing showed them to the agents at all, so a quest whose things come out of boxes -
     * Pio's recycled goods, from the boxes in Amherst - could never be finished, and every
     * agent left Maple Island with it open. Breaking one is how to find out what is inside;
     * with a quest under way it is worth a good deal more, since that is where quest things
     * come from when no monster drops them. A box that has not broken after a dozen hits is
     * left alone: some things in a map only look breakable.
     */
    /**
     * The nearest monster it can hit from here or get to. Agent1, a level-47 Fighter, spent the
     * night under a ledge in the Cave of Evil Eye walking at a monster 350 pixels overhead: the
     * rope up had been set aside after the Evil Eyes knocked it off three times, and the
     * nearest monster was still the one to go after, so the Evil Eyes beside it went unhit.
     * Something standing on no floor - in the air - is judged by distance alone, as before.
     *
     * And nearest by the way there, not as the crow flies, as bots that farm well choose: one
     * across the floor beats one straight overhead whose rope is at the far end of the map.
     * Agent3 went for monsters on a ledge above it in Sleepy Dungeon II, round by a rope, for
     * hours, with others on its own floor.
     */
    private static Optional<WorldModel.Entity> reachableMonster(WorldModel world, Point self) {
        int map = world.mapId();
        boolean hasFloors = !agents.world.MapGeometry.groundIn(map).isEmpty();
        Fighting.Attack attack = Fighting.choose(world);
        WorldModel.Entity best = null;
        double bestCost = Double.MAX_VALUE;
        for (WorldModel.Entity monster : world.visibleMonsters()) {
            double cost;
            if (Fighting.canHit(attack, self, monster.position(), MELEE_RANGE)) {
                cost = monster.position().distance(self) / 10;     // no walk at all: first
            } else if (!hasFloors || agents.world.Navigator.floorHeight(map, monster.position()).isEmpty()) {
                cost = monster.position().distance(self);
            } else {
                java.util.OptionalLong route = agents.world.Navigator.routeCost(map, self, monster.position());
                if (route.isEmpty()) {
                    continue;
                }
                cost = route.getAsLong();
            }
            if (cost < bestCost) {
                bestCost = cost;
                best = monster;
            }
        }
        return Optional.ofNullable(best);
    }

    private void somethingToBreak(List<Choice> choices, WorldModel world, Point self, Set<Integer> unfinished) {
        world.visibleReactors().stream()
                .filter(box -> boxHits.getOrDefault(box.objectId(), 0) < HITS_PER_BOX)
                .min(Comparator.comparingDouble(box -> box.position().distance(self)))
                .ifPresent(box -> {
                    double near = nearness(box.position().distance(self), disposition.scavengeRange());
                    if (near <= 0) {
                        return;
                    }
                    double score = (0.2 + disposition.greed() + (unfinished.isEmpty() ? 0 : QUEST_BOXES)) * near
                            + NEGLECT_MATTERS * neglect("box") + urgeFor("box");
                    boolean atIt = box.position().distance(self) < MELEE_RANGE;
                    int oid = box.objectId();
                    choices.add(new Choice("box", new Intent.HitReactor(oid, box.position()),
                            atIt ? "break this open" : "go and break that open", score,
                            () -> {
                                if (atIt) {
                                    boxHits.merge(oid, 1, Integer::sum);
                                }
                            }));
                });
    }

    /** Hits each box gets before it is taken not to be breakable. */
    private static final int HITS_PER_BOX = 12;

    /** How much more a box is worth with a quest under way. */
    private static final double QUEST_BOXES = 0.6;

    private final Map<Integer, Integer> boxHits = new HashMap<>();

    private void somethingToFight(List<Choice> choices, WorldModel world, Point self) {
        reachableMonster(world, self).ifPresent(monster -> {
            double distance = monster.position().distance(self);
            double range = shortOfMoney || shortOfStats
                    ? Math.max(disposition.pursuitRange(), BROKE_PURSUIT) : disposition.pursuitRange();
            // A chase under way goes on past where it would have begun one. The way up to a
            // ledge often starts by walking away from it: Agent3 in Sleepy Dungeon II set off
            // for a monster 578 pixels off, walked back towards the rope, found it 643 off and
            // out of range, wandered back, and did that for an hour. The progress watch still
            // calls off a chase that gets nowhere.
            if (commitmentTo("fight", monster.position()) > 0) {
                range *= CHASE_GOES_ROUND;
            }
            double near = nearness(distance, range);
            if (near <= 0) {
                return;
            }
            double score = ((0.2 + disposition.aggression()) * near
                    + (shortOfMoney || shortOfStats ? SHORT_OF_MONEY * near : 0))
                    // On its way to a calling elsewhere, what is on the road is worth a third:
                    // a Warrior due its second job hunted its way across every field between
                    // Henesys and Perion and never arrived.
                    // So is what is in the pocket it is walking out of to get to one.
                    * (jobAdvancementPending() && (errandMap != null || sentMap != null || walkingOut) ? ON_THE_WAY : 1)
                    + NEGLECT_MATTERS * neglect("fight") + urgeFor("fight")
                    + commitmentTo("fight", monster.position());
            // From as far as its attack reaches: a Bowman shoots from where it stands.
            boolean withinReach = Fighting.canHit(Fighting.choose(world), self, monster.position(), MELEE_RANGE);
            // However many monsters it goes after, a chase that lands no hit is one chase.
            // Agent3 climbed a rope in Sleepy Dungeon II after two monsters by turns, 330
            // pixels apart, fell back off it, and did that for hours: each switch started the
            // progress watch afresh, and it never once gave up. What is in reach is still hit.
            if (!withinReach) {
                if (chasingSince >= 0 && decisionsMade - chasingSince > CHASE_WITHOUT_A_HIT) {
                    chaseGivenUpAt = decisionsMade;
                    chasingSince = -1;
                }
                if (decisionsMade - chaseGivenUpAt < CHASES_REST) {
                    return;
                }
            }
            Intent intent = withinReach
                    ? new Intent.Attack(monster.objectId(), monster.position())
                    : new Intent.MoveTo(monster.position());
            String goal = withinReach
                    ? "hit what is in front of me"
                    : "get closer to the thing I can see";
            Point where = monster.position();
            choices.add(new Choice("fight", intent, goal, score,
                    withinReach ? this::hit : () -> chasing(where)));
        });
    }

    /**
     * Something owed to an NPC in sight.
     *
     * Scored high and rising with neglect, because an agent has no idea what a quest asked for
     * and the only way to find out whether it is done is to go back and offer.
     */
    private void unfinishedBusiness(List<Choice> choices, WorldModel world, Point self,
                                    Set<Integer> unfinished) {
        // Quests wait while it goes for its calling. A talker beside the Magician's statue in
        // Lith Harbor walked to and fro to hand a quest in elsewhere in the map, the score for
        // it climbing with every decision it was not done, and never once spoke to the statue.
        if (jobAdvancementPending()) {
            return;
        }
        errandFor(world, unfinished).ifPresent(errand -> {
            WorldModel.Entity host = errand.npc();
            double distance = host.position().distance(self);
            double score = 0.8 + NEGLECT_MATTERS * neglect("errand") + urgeFor("errand")
                    + commitmentTo("errand", host.position());
            if (!IntentExecutor.canSpeakTo(world.mapId(), self, host.position(), NPC_RANGE)) {
                Point where = host.position();
                int npc = host.typeId();
                choices.add(new Choice("errand", new Intent.MoveTo(approach(world, self, host.position())),
                        "go back to the one I owe something", score,
                        () -> {
                            settingOff("errand", where);
                            walkedBackTo(npc, unfinished, world.level());
                        }));
                return;
            }
            choices.add(new Choice("errand",
                    new Intent.CompleteQuest(errand.questId(), host.typeId(), host.position()),
                    "see if what I owe is done", score,
                    () -> {
                        lastHandIn.put(errand.questId(), decisionsMade);
                        walksBack.remove(host.typeId());
                        handInsAtLevel.merge(errand.questId(), new int[] {1, world.level()},
                                (was, now) -> was[1] == now[1] ? new int[] {was[0] + 1, was[1]} : now);
                        spokeToSomeone();
                        arrived();
                    }));
        });
    }

    /**
     * A shopkeeper, when the agent needs one.
     *
     * Needing one is a full bag with something spare in it - the loot it walks past is the
     * cost of not going - or
     * knowing what heals and carrying none of it, with money to buy some. A shopkeeper is
     * anyone whose conversation has opened a shop before; one in sight is walked to and
     * talked to, and the counter does the rest. One elsewhere becomes a reason to travel,
     * weighed with every other in {@link Places}.
     *
     * Any shop buys, so a full bag takes the agent to whichever is nearest. Only some sell
     * what heals, and going for that took an agent to the pet-food seller on Pet-Walking
     * Road forty times an hour for potions it had never stocked; so running out of what
     * heals goes only to somebody seen with it on their shelves.
     */
    private void somewhereToSell(List<Choice> choices, WorldModel world, Mind mind, Point self,
                                 long tick) {
        shopMaps = Set.of();
        if (!needsAShop(world, mind, tick)) {
            return;
        }
        boolean toSell = somethingToSell(world, mind, tick);
        Set<String> keepers = toSell ? shopkeepers(mind)
                : Wardrobe.needsAWeapon(world) ? weaponSellers(mind, world)
                : Fighting.wantsAmmunition(world) ? ammunitionSellers(mind, world)
                : Shopkeeping.needsReturnScrolls(world) && !scrollSellers(mind).isEmpty() ? scrollSellers(mind)
                : knownHealers(mind).stream().anyMatch(item -> world.inventory().count(itemIdIn(item)) > 0)
                        ? stocking(mind, knownManaRestorers(mind))
                        : stocking(mind, knownHealers(mind));
        keepers.removeAll(noUseNow(mind, world));
        Optional<WorldModel.Entity> keeper = world.visibleNpcs().stream()
                .filter(npc -> keepers.contains("npc:" + npc.typeId()))
                .filter(npc -> decisionsMade - shopTriedAt.getOrDefault(npc.typeId(), -SHOP_AGAIN) >= SHOP_AGAIN)
                .min(Comparator.comparingDouble(npc -> npc.position().distance(self)));
        if (keeper.isEmpty()) {
            Set<String> maps = new HashSet<>();
            String here = KnownWorld.mapRef(world.mapId());
            for (String who : keepers) {
                lastSeenIn(mind, who).filter(map -> !map.equals(here)).ifPresent(maps::add);
            }
            shopMaps = Set.copyOf(maps);
            return;
        }
        WorldModel.Entity npc = keeper.get();
        double score = SHOP_URGENCY + NEGLECT_MATTERS * neglect("shop")
                + commitmentTo("shop", npc.position());
        String why = toSell ? "sell what I cannot carry"
                : Wardrobe.needsAWeapon(world) ? "buy a weapon I can fight with"
                : Fighting.wantsAmmunition(world) ? "buy something to fire"
                : Shopkeeping.needsReturnScrolls(world) && !scrollSellers(mind).isEmpty() ? "buy scrolls home"
                : "buy something that heals";
        if (!IntentExecutor.canSpeakTo(world.mapId(), self, npc.position(), NPC_RANGE)) {
            Point where = npc.position();
            choices.add(new Choice("shop", new Intent.MoveTo(where),
                    "go and " + why, score, () -> settingOff("shop", where)));
            return;
        }
        choices.add(new Choice("shop", new Intent.TalkTo(npc.objectId(), npc.typeId(), npc.position()),
                why, score, () -> {
                    shopTriedAt.put(npc.typeId(), decisionsMade);
                    arrived();
                }));
    }

    /** Enough to outrank a fight: a full bag makes every kill worth only its money. */
    private static final double SHOP_URGENCY = 2.0;

    /** Decisions before walking up to a shopkeeper who did not open a shop again. */
    private static final int SHOP_AGAIN = 30;

    /** Sizes up the bag the way the counter will, without standing at one. */
    private static final Shopkeeping APPRAISER = new Shopkeeping();

    /**
     * A full bag with something in it a shop would take. Full of nothing spare, a shop is no
     * help: a Thief's equipment and etc bags filled with gear it had not the DEX to wear and
     * stacks it was keeping, and it rode the Danger Zone Taxi 161 times in a day between
     * Glibber and the El Nath shop, selling nothing at either.
     */
    static boolean somethingToSell(WorldModel world, Mind mind, long tick) {
        return world.inventoryFull(tick) && APPRAISER.anythingSpare(world, mind);
    }

    /** Whether the agent has business with a shop: something to sell, or nothing left that heals. */
    static boolean needsAShop(WorldModel world, Mind mind, long tick) {
        if (somethingToSell(world, mind, tick)) {
            return true;
        }
        if (world.inventory().meso() < MONEY_FOR_POTIONS) {
            return false;
        }
        // Nothing left to fire is as good as no weapon at all for a Bowman, and no weapon its
        // job fights with is no weapon at all.
        if (Fighting.wantsAmmunition(world) || Wardrobe.needsAWeapon(world)) {
            return true;
        }
        if (Shopkeeping.needsReturnScrolls(world) && !scrollSellers(mind).isEmpty()) {
            return true;
        }
        Set<String> healers = knownHealers(mind);
        // Running low is reason enough, not only running out: a Warrior walked into its
        // second-job test with one red potion and four blue, its third try at the marbles,
        // and was at a fifth of its health inside within minutes.
        int carried = healers.stream().mapToInt(item -> world.inventory().count(itemIdIn(item))).sum();
        if (!healers.isEmpty() && carried < HEALERS_LOW && !stocking(mind, healers).isEmpty()) {
            return true;
        }
        // And with a job, something for mana: its attacks are skills now, paid for in MP, and
        // with nothing to drink for it a Magician is left swinging a wand.
        Set<String> mana = knownManaRestorers(mind);
        return world.job() > 0 && !mana.isEmpty()
                && mana.stream().allMatch(item -> world.inventory().count(itemIdIn(item)) == 0)
                && !stocking(mind, mana).isEmpty();
    }

    /** Items the agent has seen restore its mana, as refs. */
    private static Set<String> knownManaRestorers(Mind mind) {
        Set<String> restorers = new HashSet<>();
        for (Belief belief : mind.semantic().liveBeliefs()) {
            if (belief.predicate().equals("restores_mp") && belief.object().equals("true")
                    && itemIdIn(belief.subject()) > 0) {
                restorers.add(belief.subject());
            }
        }
        return restorers;
    }

    /** Fewer healing items than this, with money for more, and it goes to buy some. */
    private static final int HEALERS_LOW = 15;

    /** Items the agent has seen restore its health, as refs. */
    private static Set<String> knownHealers(Mind mind) {
        Set<String> healers = new HashSet<>();
        for (Belief belief : mind.semantic().liveBeliefs()) {
            if (belief.predicate().equals("restores_hp") && belief.object().equals("true")
                    && itemIdIn(belief.subject()) > 0) {
                healers.add(belief.subject());
            }
        }
        return healers;
    }

    /**
     * Who sells something to fire from the weapon in hand - or, if it has never seen anybody
     * sell any, every shopkeeper, to look. A shop that has nothing is written off by the usual
     * "no use" note, so this does not go round the same counter for ever.
     */
    private static Set<String> ammunitionSellers(Mind mind, WorldModel world) {
        int weapon = Fighting.weaponKind(world);
        Set<String> sellers = new HashSet<>();
        for (Belief belief : mind.semantic().liveBeliefs()) {
            if (belief.predicate().equals("sells") && Fighting.fires(weapon, itemIdIn(belief.object()))) {
                sellers.add(belief.subject());
            }
        }
        return sellers.isEmpty() ? shopkeepers(mind) : sellers;
    }

    /** Who sells a weapon its job fights with, or every shopkeeper if it has seen none. */
    private static Set<String> weaponSellers(Mind mind, WorldModel world) {
        Set<String> sellers = new HashSet<>();
        for (Belief belief : mind.semantic().liveBeliefs()) {
            int weapon = Fighting.kindOfWeapon(itemIdIn(belief.object()));
            if (belief.predicate().equals("sells") && weapon != Fighting.NONE
                    && Fighting.weaponSuits(weapon, world.job())) {
                sellers.add(belief.subject());
            }
        }
        return sellers.isEmpty() ? shopkeepers(mind) : sellers;
    }

    /** Shopkeepers seen with any of these on their shelves. */
    /** Whoever it has seen with scrolls home on their shelves. */
    private static Set<String> scrollSellers(Mind mind) {
        return stocking(mind, Set.of("item:" + Shopkeeping.RETURN_SCROLL));
    }

    private static Set<String> stocking(Mind mind, Set<String> items) {
        Set<String> keepers = new HashSet<>();
        for (Belief belief : mind.semantic().liveBeliefs()) {
            if (belief.predicate().equals("sells") && items.contains(belief.object())) {
                keepers.add(belief.subject());
            }
        }
        return keepers;
    }

    private static int itemIdIn(String itemRef) {
        if (!itemRef.startsWith("item:")) {
            return -1;
        }
        try {
            return Integer.parseInt(itemRef.substring("item:".length()));
        } catch (NumberFormatException notAnId) {
            return -1;
        }
    }

    /** Enough for a handful of the cheapest potions. */
    private static final int MONEY_FOR_POTIONS = 100;

    /**
     * Shops that sold it nothing and bought nothing from it last time, while nothing has
     * changed since: same money, nothing new in its bags. Going back would go the same way.
     */
    private Set<String> noUseNow(Mind mind, WorldModel world) {
        Set<String> useless = new HashSet<>();
        String meso = String.valueOf(world.inventory().meso());
        for (Belief belief : mind.semantic().liveBeliefs()) {
            if (belief.predicate().equals("shop_was_no_use") && belief.object().equals(meso)
                    && belief.lastSeen() >= newThingSince) {
                useless.add(belief.subject());
            }
        }
        return useless;
    }

    private static Set<String> shopkeepers(Mind mind) {
        Set<String> keepers = new HashSet<>();
        for (Belief belief : mind.semantic().liveBeliefs()) {
            if (belief.predicate().equals("runs_shop") && belief.object().equals("true")) {
                keepers.add(belief.subject());
            }
        }
        return keepers;
    }

    /**
     * Which visible NPC is worth a decision.
     *
     * The nearest one used to win by default, and that is how an agent stood in Southperry
     * for half an hour among people it had already met while Shanks - who sells the only
     * passage off the island - waited two platforms above it, seen fourteen times and never
     * approached. One agent's high-water mark was y=140, which is exactly the height of the
     * NPC it had already spoken to.
     *
     * So somebody it has never spoken to outranks somebody it has, and among equals the
     * nearest still wins. First-hand conversations only: an inherited one was a
     * predecessor's, and finding out for yourself is the point.
     */
    private Optional<WorldModel.Entity> worthTalkingTo(WorldModel world, Mind mind,
                                                       Point self) {
        Set<String> met = spokenTo(mind);
        // Somebody with a quest not yet asked about is as worth seeing as a stranger. Heena,
        // once heard, fell behind Sera, a stranger across the map; after Sera the doors
        // outscored going back, and Heena's quest - the one Sera was waiting to finish - was
        // never asked about by anybody.
        Comparator<WorldModel.Entity> strangersFirst = Comparator.comparingInt(
                npc -> met.contains("npc:" + npc.typeId()) && !hasSomethingToOffer(npc) ? 1 : 0);
        // Stranded, everybody has been heard and somebody here is the way out; ask whoever was
        // asked longest ago, so the asking goes round the room rather than back to the nearest.
        if (strandedHere) {
            strangersFirst = strangersFirst.thenComparingInt(npc -> greetedAt.getOrDefault(npc.typeId(), -1));
        }
        Set<String> stranders = strandedBy(mind);
        silentOnes = doesNotAnswer(mind);
        // Whoever it came for about its calling, if they are here, before anybody else.
        if (jobAdvancementPending()) {
            Optional<WorldModel.Entity> calling = world.visibleNpcs().stream()
                    .filter(npc -> npc.typeId() == errandNpc)
                    .filter(npc -> !outOfMind(npc.position()))
                    .findFirst();
            if (calling.isPresent()) {
                return calling;
            }
            // And nobody else on the way: a Warrior at level 35 set off for its trainer and
            // went to see what a stranger on a ledge in Nautilus Harbor wanted, every time it
            // passed through, and never got out of the harbour.
            if (!strandedHere) {
                return Optional.empty();
            }
        }
        return world.visibleNpcs().stream()
                .filter(npc -> !stranders.contains("npc:" + npc.typeId()))
                // Nor somebody it has just failed to reach. Chosen anyway, the choice was
                // thrown out afterwards with nobody in its place: a stranger on a ledge above
                // Happyville won every time, was dropped every time, and the NPC who takes
                // people home stood a few steps away, never once considered.
                .filter(npc -> !outOfMind(npc.position()))
                .filter(this::stillWorthAsking)
                .min(strangersFirst.thenComparingDouble(
                        npc -> npc.position().distance(self)));
    }

    /**
     * Whether this one is worth choosing at all just now.
     *
     * The check used to happen after the choice was made, which meant one rejected candidate
     * cost the agent the whole decision - nobody else was considered. It mattered because
     * some NPCs never answer: the server logs "NPC 21000 is not coded", no dialogue window
     * opens, so no conversation is ever recorded and they stay strangers forever. An agent
     * in Southperry picked the nearest such stranger, got nothing, was barred from asking it
     * again for six hundred decisions, and produced no talk option at all in the meantime -
     * while Shanks, three platforms up and the only reason to be in that map, went
     * unconsidered because the selection had already been spent.
     */
    /**
     * Somebody in sight with a quest not yet asked about, or who finishes a quest under way
     * that has not yet been offered to them. Each is tried once, so this runs out; and in case
     * something keeps it from running out, it holds the agent for so long and no longer.
     */
    private boolean somethingToDoHere(WorldModel world, Mind mind) {
        if (decisionsHere > BUSINESS_HOLDS) {
            return false;
        }
        Set<String> stranders = strandedBy(mind);
        Set<Integer> started = startedQuests(mind);
        for (WorldModel.Entity npc : world.visibleNpcs()) {
            if (stranders.contains("npc:" + npc.typeId())) {
                continue;
            }
            if (hasSomethingToOffer(npc)) {
                return true;
            }
            for (int quest : QuestBoard.endedBy(npc.typeId())) {
                if (started.contains(quest) && !lastHandIn.containsKey(quest)) {
                    return true;
                }
            }
        }
        return false;
    }

    /** Decisions in one map that quests in it can keep an agent from leaving. */
    private static final int BUSINESS_HOLDS = 300;

    private boolean hasSomethingToOffer(WorldModel.Entity npc) {
        return QuestBoard.offeredBy(npc.typeId()).stream()
                .filter(this::couldStart)
                .anyMatch(quest -> !questsTried.contains(quest));
    }

    private boolean stillWorthAsking(WorldModel.Entity npc) {
        if (npc.typeId() == errandNpc) {
            return true;
        }
        if (hasSomethingToOffer(npc)) {
            return true;        // taking a quest does not depend on them having anything to say
        }
        if (silentOnes.contains("npc:" + npc.typeId())) {
            return false;
        }
        Integer greeted = greetedAt.get(npc.typeId());
        return greeted == null || decisionsMade - greeted >= askAgainAfter()
                || passageAskedAgain(npc.typeId(), greeted);
    }

    /**
     * Who the agent has spoken to, got nothing from, and has left alone long enough.
     *
     * Somebody who named a price is finished with - the agent already holds what they had to
     * give, and wants_first will bring it back when it can pay. Somebody who said nothing
     * useful is a different case entirely and had no way back at all: met, therefore not a
     * stranger, therefore nowhere worth travelling to. That is how an agent came away from
     * Shanks empty-handed during the window when dialogues were timing out and never
     * returned to the one person holding the way off the island.
     *
     * The cooldown is the same one that stops it pestering anybody else, so this cannot
     * become a loop: it will travel back, and then wait its turn to ask.
     */
    private Set<String> worthHearingAgain(KnownWorld known) {
        Set<String> again = new HashSet<>();
        Set<String> alreadyTold = known.whoNamedAPrice();
        for (String who : known.everyoneSpokenTo()) {
            if (alreadyTold.contains(who)) {
                continue;
            }
            Integer asked = greetedAt.get(npcIdIn(who));
            if (asked == null || decisionsMade - asked >= WORTH_ANOTHER_ASK) {
                again.add(who);
            }
        }
        return again;
    }

    /**
     * Everyone who has taken this agent somewhere it could not leave.
     *
     * Declining their offer is not enough on its own: an NPC it has spoken to and "learned
     * nothing from" is somebody worth going back to, so it walked up, heard the same offer,
     * said no, and did it again.
     */
    private static Set<String> strandedBy(Mind mind) {
        Set<String> who = new HashSet<>();
        for (Belief belief : mind.semantic().liveBeliefs()) {
            if (belief.predicate().equals("strands_you")) {
                who.add(belief.subject());
            }
        }
        return who;
    }

    /** Who does not answer, as of the last time anybody was chosen to talk to. */
    private Set<String> silentOnes = Set.of();

    /** Everyone this agent has found does not answer when spoken to. */
    static Set<String> doesNotAnswer(Mind mind) {
        long now = mind.episodic().byId(mind.episodic().latestId())
                .map(agents.memory.Episode::tick).orElse(0L);
        Set<String> who = new HashSet<>();
        for (Belief belief : mind.semantic().liveBeliefs()) {
            if (belief.predicate().equals("does_not_answer") && now - belief.lastSeen() < SILENCE_LASTS) {
                who.add(belief.subject());
            }
        }
        // Whatever was said or inherited about the Door of Dimension was about somebody
        // else's door: see DOOR_SILENT_IN.
        who.remove("npc:" + ThirdJob.DOOR);
        return who;
    }

    /**
     * How long finding somebody silent counts for, since it was last found so.
     *
     * For ever, it was wrong for ever: a shop menu left open with no choice made held every
     * conversation shut, so for 550 greetings in a row nobody answered anybody, and 27 NPCs -
     * John, Mr. Oh and others who talk perfectly well - were written down as silent and passed
     * to the next generation. Now the agent tries again after a while. Somebody truly silent
     * is found so again, which renews it; somebody who answers simply stops counting.
     */
    static final long SILENCE_LASTS = 6_000;

    /**
     * Settles each greeting that has had long enough to be answered.
     *
     * Answered means a dialogue window came back, which is what {@code talks_in} records. An
     * NPC that has ever answered is never called silent: once it has spoken, a missed hello
     * is more likely a busy moment than a person with nothing to say.
     */
    private void listenForAnswers(Mind mind, long tick) {
        if (greetingSentAt.isEmpty()) {
            return;
        }
        Set<String> heard = spokenTo(mind);
        for (var sent = greetingSentAt.entrySet().iterator(); sent.hasNext(); ) {
            var greeting = sent.next();
            String who = "npc:" + greeting.getKey();
            if (heard.contains(who)) {
                silences.remove(greeting.getKey());
                greetingMapOf.remove(greeting.getKey());
                sent.remove();
            } else if (decisionsMade - greeting.getValue() > ANSWER_WITHIN) {
                sent.remove();
                Integer greetedIn = greetingMapOf.remove(greeting.getKey());
                if (greeting.getKey() == ThirdJob.DOOR) {
                    // Once is enough here: it answers its own family at once or not at all.
                    if (greetedIn != null && greetedIn > 0) {
                        mind.saw(who, DOOR_SILENT_IN, KnownWorld.mapRef(greetedIn), tick);
                    }
                } else if (silences.merge(greeting.getKey(), 1, Integer::sum) >= SILENT_AFTER) {
                    mind.saw(who, "does_not_answer", "true", tick);
                }
            }
        }
    }

    /** Everyone this agent has heard speak for itself, rather than been told about. */
    static Set<String> spokenTo(Mind mind) {
        Set<String> met = new HashSet<>();
        for (Belief belief : mind.semantic().liveBeliefs()) {
            if (belief.predicate().equals("talks_in")
                    && belief.provenance() == Belief.Provenance.FIRST_HAND) {
                met.add(belief.subject());
            }
        }
        return met;
    }

    /**
     * Where to walk to speak to somebody: where they stand, or - when nothing walks there -
     * below them along its own floor, from where they can be clicked as a player would.
     * Dances with Balrog stands on a ledge in the Warriors' Sanctuary that no floor reaches;
     * a fighter walked at the ledge until it gave up, and left without the Warrior's calling.
     */
    static Point approach(WorldModel world, Point self, Point npc) {
        int map = world.mapId();
        if (agents.world.MapGeometry.groundIn(map).isEmpty() || agents.world.Navigator.nextStep(map, self, npc).isPresent()
                || self.distance(npc) < NPC_RANGE) {
            return npc;
        }
        // The floors beneath them, nearest first, for the first one there is a way to.
        for (int below = npc.y + FLOOR_GAP; below < npc.y + ON_SCREEN_BELOW; below += FLOOR_GAP) {
            Optional<Integer> floor = agents.world.Navigator.floorHeight(map, new Point(npc.x, below));
            if (floor.isPresent() && floor.get() > npc.y) {
                Point stand = new Point(npc.x, floor.get());
                if (stand.distance(self) < NPC_RANGE || agents.world.Navigator.nextStep(map, self, stand).isPresent()) {
                    return stand;
                }
                below = Math.max(below, floor.get());
            }
        }
        // Nor anything straight below: a floor beside them, on the same screen, will do. The
        // Magician's instructor at the top of the tree north of Ellinia stands on a ledge no
        // floor reaches, and the floor beneath it ends seventeen pixels short of where he
        // stands - so he was walked at along the ground three thousand pixels below, for hours.
        Point best = null;
        for (int dx = -ASIDE; dx <= ASIDE; dx += FLOOR_GAP) {
            Optional<Integer> floor = Optional.empty();
            for (int below = npc.y + FLOOR_GAP; below < npc.y + ON_SCREEN_BELOW && floor.isEmpty(); below += FLOOR_GAP) {
                floor = agents.world.Navigator.floorHeight(map, new Point(npc.x + dx, below)).filter(y -> y > npc.y);
            }
            if (floor.isEmpty()) {
                continue;
            }
            Point stand = new Point(npc.x + dx, floor.get());
            if ((best == null || stand.distance(npc) < best.distance(npc))
                    && (stand.distance(self) < NPC_RANGE || agents.world.Navigator.nextStep(map, self, stand).isPresent())) {
                best = stand;
            }
        }
        if (best != null) {
            return best;
        }
        return new Point(npc.x, agents.world.Navigator.heightAlongFloor(map, self, npc.x).orElse(self.y));
    }

    /** How far to either side of somebody a floor to speak to them from is looked for. */
    private static final int ASIDE = 200;

    private static final int FLOOR_GAP = 10;
    private static final int ON_SCREEN_BELOW = 300;

    private void someoneToTalkTo(List<Choice> choices, WorldModel world, Mind mind, Point self) {
        worthTalkingTo(world, mind, self).ifPresent(npc -> {
            // In a job test, the one inside is spoken to with the marbles, or to leave, and not
            // otherwise: he only asks for thirty Dark Marbles again, and the monsters that drop
            // them are all around.
            if (inATest(world) && npc.typeId() != errandNpc) {
                return;
            }
            double distance = npc.position().distance(self);
            // Somebody known to take you elsewhere is not somebody to take a quest from while
            // a quest under way can still be finished on foot here. Shanks's ferry is a quest:
            // starting it takes the fare and sails, with no question asked that a "not yet"
            // could answer - Agent2 went to Victoria with Pio's and Sen's quests open.
            String here = KnownWorld.mapRef(world.mapId());
            boolean holdOn = takesYouAway(mind, npc.typeId(), here)
                    && questToHandIn(mind, world, here, false).isPresent();
            Optional<Integer> offer = holdOn ? Optional.empty() : QuestBoard.offeredBy(npc.typeId()).stream()
                    .filter(q -> !questsTried.contains(q))
                    .filter(this::couldStart)
                    .findFirst();
            // The NPC that named a price this agent can now pay is the one it came back
            // for, so neither "said hello recently" nor an ordinary quest marker should be
            // able to talk it out of the conversation it made the journey for.
            boolean cameBackFor = npc.typeId() == errandNpc;
            Integer greeted = greetedAt.get(npc.typeId());
            if (offer.isEmpty() && !cameBackFor
                    && greeted != null && decisionsMade - greeted < askAgainAfter()
                    && !passageAskedAgain(npc.typeId(), greeted)) {
                return;     // nothing new to say to this one, for now
            }
            // Something on offer is worth crossing a map for; a chat is worth a wander.
            // Needing levels, a quest on offer keeps its worth - quests are experience too - but
            // a chat with somebody new is worth much less than a hunt.
            // Stalled on foot, whoever offers passage is who it came to see.
            boolean passage = levellingStalled && offersPassage(mind, npc.typeId());
            double appeal = cameBackFor || passage ? 1.0
                    : offer.isPresent() ? 0.7
                    : (0.2 + disposition.curiosity() * 0.3) * (shortOfStats && !levellingStalled ? LEVELLING_TALK : 1);
            double score = appeal + NEGLECT_MATTERS * neglect("talk") + urgeFor("talk")
                    + commitmentTo("talk", npc.position());

            if (!IntentExecutor.canSpeakTo(world.mapId(), self, npc.position(), NPC_RANGE)) {
                Point where = npc.position();
                choices.add(new Choice("talk", new Intent.MoveTo(approach(world, self, npc.position())),
                        "go and see what that one wants", score,
                        () -> settingOff("talk", where)));
                return;
            }
            // Taking what somebody offers and hearing what they have to say are different
            // things, and the quest marker used to win both. Shanks offers quest 1028, so an
            // agent standing in front of him took the quest every time and never once opened
            // a conversation - which is where "do you want to go to Victoria Island? It costs
            // 150 mesos" lives. The model could read that perfectly and was never shown it.
            //
            // So somebody never heard from gets listened to first. The quest is still there
            // afterwards; the sentence might not be.
            // Having tried counts, even when nothing came back. Some NPCs never answer -
            // the server calls them "not coded" - so no conversation is ever recorded, and
            // insisting on one first meant an agent said hello to somebody who cannot speak
            // three hundred and eighty-five times in half an hour and did nothing else. The
            // quest kept them permanently worth asking; the silence kept them permanently
            // unheard. Say hello once, then take what they are offering.
            boolean neverHeardThemSpeak = !spokenTo(mind).contains("npc:" + npc.typeId())
                    && !greetedAt.containsKey(npc.typeId());
            // Unless it came back to talk. Going back to its trainer at level 30 is going back
            // to hear what comes next, and that is said in conversation; a trainer with a quest
            // on offer got the quest asked about instead, every time, and the letter that
            // starts a second job was never handed over.
            if (offer.isPresent() && !neverHeardThemSpeak && !cameBackFor) {
                choices.add(new Choice("talk",
                        new Intent.StartQuest(offer.get(), npc.typeId(), npc.position()),
                        "take whatever this one is offering", score,
                        () -> {
                            questsTried.add(offer.get());
                            spokeToSomeone();
                            arrived();
                        }));
                return;
            }
            choices.add(new Choice("talk",
                    new Intent.TalkTo(npc.objectId(), npc.typeId(), npc.position()),
                    "say hello and see what happens", score,
                    () -> {
                        if (npc.typeId() == rideWanted) {
                            rideAskedAt.put(npc.typeId(), decisionsMade);
                            askedForARide(mind, npc.typeId());
                        }
                        greetedAt.put(npc.typeId(), decisionsMade);
                        greetingSentAt.putIfAbsent(npc.typeId(), decisionsMade);
                        greetingMapOf.putIfAbsent(npc.typeId(), lastMapId);
                        spokeToSomeone();
                        arrived();
                    }));
        });
    }

    private void awayOutOfHere(List<Choice> choices, WorldModel world, Mind mind, Point self,
                               boolean stale) {
        // Where it was told to take passage from, it waits for the passage: no door out. With
        // nothing to hunt at Ellinia Station, Agent1 and Agent2 walked out to Ellinia, were sent
        // back, and walked out again, seven times each.
        if (KnownWorld.mapRef(world.mapId()).equals(travelOrder)) {
            return;
        }
        // Picking a candidate is not the same as setting off for one. Committing here, while
        // merely scoring the option, meant the commitment bonus applied on the very first
        // decision an agent ever made and the door beat everything for the rest of its life -
        // seven tests said so at once.
        if (fareOnTheWay(choices, world, mind, self)) {
            return;         // buying the ticket for a ride further on
        }
        // Not asking for a ride while the ticket for one further on is sold somewhere else.
        if (fareMap == null && rideOnTheWay(choices, world, mind, self)) {
            return;         // the way on is somebody to ask, not a door
        }
        boolean alreadyOnTheWay = committedPortal != null;
        if (doorInMind == null) {
            doorInMind = chooseDoor(doorsWithinReach(world, self, mind), mind, world.mapId(),
                    "player:" + world.characterId());
        }
        WorldModel.PortalTarget door = alreadyOnTheWay ? committedPortal : doorInMind;
        if (door == null) {
            // Every door here has been tried and none of them did anything. An agent in a room
            // with no working way out should get on with what is in the room, not keep walking
            // into the walls - which is what fifty-two attempts at one tutorial portal looked
            // like from the outside.
            return;
        }

        // Wearing out a place makes the door more attractive; already being on the way makes it
        // much more so, because a door abandoned halfway is a door never reached. That was
        // learned the hard way: an agent once spent a two-minute run taking a single step
        // towards a door and then thinking better of it, over and over.
        // Scaled by how long the agent has been here, rather than offered at full strength on
        // arrival. Flat wanderlust made a door outscore a monster from the first decision in
        // every map, and the agent stopped fighting altogether: three minutes of measurement
        // came back 91% walking, 9% doors, and no combat whatsoever. A door is worth taking
        // when you have worn a place out, not the moment you get there.
        // No neglect term here, unlike every other option. Neglect asks "when did the agent
        // last do this", which is the right question for fighting or talking - things you do
        // over and over in one place - and the wrong one for leaving. An agent should walk
        // out because a map is spent, not because it has not walked out lately. With neglect
        // in, the door won every attention span regardless, and since reaching one costs
        // dozens of steps the agent spent 88% of its life walking to exits.
        // An errand is the one reason to leave that does not have to wait for a map to wear
        // out. Everything else here is a measure of boredom; this is the agent knowing where
        // it is going and what is waiting when it arrives.
        double wornOut = Math.min(1.0, (double) decisionsHere / disposition.patience());
        double boredom = (0.3 + disposition.wanderlust()) * wornOut
                + (stale ? 1.0 : 0)
                + urgeFor("door")
                + (alreadyOnTheWay ? COMMITTED : 0)
                // The model looked at every place the agent could go and picked one. That is a
                // decision about the next few minutes, and letting the nearest snail outvote it
                // made the model's choices lean rather than decide.
                + (destinationFromModel && destination != null ? COMMITTED : 0)
                // Somewhere it can walk to pays at least twice what it is earning here: the
                // field is outgrown, however much is still alive in it.
                + (outgrownHere ? OUTGROWN_PULL : 0);
        // A quest to ask for or hand in, with the person right here, is not a map worn out,
        // however well the agent knows it. Mushroom Town is known by heart from birth, so it
        // was stale on arrival: a wanderer walked out past Heena without asking her for
        // anything, and another left carrying her quest with Sera, who finishes it, in sight.
        if (somethingToDoHere(world, mind)) {
            boredom = 0;
        }
        // Nor while whoever its calling waits on is in this very map. Agent3 climbed the tree
        // north of Ellinia to within a few hundred pixels of the instructor, Grendel's letter in
        // its bag, then took a fancy to three strangers three maps off - urged on to explore -
        // and walked the whole tree back down and out.
        if (jobAdvancementPending() && errandNpc >= 0
                && world.visibleNpcs().stream().anyMatch(npc -> npc.typeId() == errandNpc)) {
            boredom = 0;
        }
        // Nor where it was told to take passage: it waits there for the boat.
        if (KnownWorld.mapRef(world.mapId()).equals(travelOrder)) {
            boredom = 0;
        }
        // Walking out of a pocket is going for its calling, by the only way left.
        boolean outOfThePocket = doorOutOfThePocket && door == doorInMind;
        double score = boredom
                + (errandMap != null || sentMap != null || !shopMaps.isEmpty() || outOfThePocket ? ERRAND : 0)
                // A calling elsewhere outweighs anything to chat about here. Henesys has quests
                // on every corner, and a talker with the INT for Magician started and handed
                // them in one after another, the Magician's statue a door-score away for good.
                + (errandMap != null && errandForACalling || sentMap != null && jobAdvancementPending()
                        || outOfThePocket ? CALLING_PULL : 0)
                // A map that has killed it twice at about this level is a map to get out of.
                + (deathsHere >= 2 ? LEAVE_A_KILLING_GROUND : 0);

        if (atPortal(world.mapId(), self, door.position())) {
            choices.add(new Choice("door",
                    new Intent.EnterPortal(door.name(), door.position()),
                    "see where this goes", score,
                    () -> {
                        // putIfAbsent, not put. Walking into the same door again must not
                        // restart its clock, or a door tried every six decisions and judged
                        // after twelve is never judged at all - which is how one agent came
                        // to walk into the same tutorial portal fifty-two times while the
                        // machinery for noticing sat there working perfectly.
                        doorsAwaitingVerdict.putIfAbsent(portalRef(world.mapId(), door.name()),
                                decisionsMade);
                        lastDoorTriedAt = currentTick;
                        committedPortal = null;
                        doorInMind = null;      // used it; next time, choose afresh
                        arrived();
                    }));
            return;
        }
        // The door and how far off it is, in the goal: every diagnosis of this behaviour so
        // far has been inference from positions, because the trace could say which kind of
        // thing won but never which door or how distant.
        choices.add(new Choice("door", new Intent.MoveTo(door.position()),
                "walk to a way out: " + door.name() + " "
                        + Math.round(door.position().distance(self)) + "px away ["
                        + whyThisDoor + "]", score, () -> {
                    committedPortal = door;
                    // Register it as the journey too, not just as a committed portal. Two
                    // commitment mechanisms meant a door and a conversation could both be
                    // "under way" at once, each adding its bonus, which is the oscillation
                    // this was all meant to stop. settingOff overwrites, so there is exactly
                    // one thing an agent is in the middle of.
                    settingOff("door", door.position());
                }));
    }

    /**
     * The doors in this map the agent could actually walk to from where it stands, and has
     * not just given up trying to reach.
     *
     * Choosing among every door in the map meant choosing one it had no way to reach: it set
     * off, got nowhere, gave up - and chose the same door again, because nothing about the
     * choice had changed. An agent paced a ledge for as long as anyone watched while the
     * door option it kept rejecting scored 3.3 against wander's scraps.
     */
    private List<WorldModel.PortalTarget> doorsWithinReach(WorldModel world, Point self, Mind mind) {
        List<WorldModel.PortalTarget> reachable = world.portals().stream()
                .filter(door -> !outOfMind(door.position()))
                .filter(door -> atPortal(world.mapId(), self, door.position())
                        || agents.world.Navigator.nextStep(world.mapId(), self, door.position()).isPresent())
                .toList();
        return reachable;
    }

    /**
     * Going back and forth between two maps: whichever rule proposes the door back, it is not
     * taken while there is another. The new generation's first ten minutes were three agents
     * crossing between Southperry and Split Road every second and a half.
     */
    private List<WorldModel.PortalTarget> notBackIfBouncing(List<WorldModel.PortalTarget> portals,
                                                            KnownWorld known, int mapId) {
        if (!bouncing() || cameFrom == null) {
            return portals;
        }
        // Unless the door back is the way to where it is going, and going on from there does not
        // send it straight back: Orbis Station's ticket booth and the usher's ride are back
        // through Orbis' top door, and with that door struck off a Bandit owed its third job
        // across the sea wandered Orbis for twenty minutes at a time.
        String here = KnownWorld.mapRef(mapId);
        boolean backIsOnward = doorBackIsTheWayOn(known, here, cameFrom);
        List<WorldModel.PortalTarget> onward = portals.stream()
                .filter(door -> backIsOnward || !known.destinationOf(KnownWorld.portalRef(mapId, door.name()))
                        .map(cameFrom::equals).orElse(false))
                .toList();
        // Only if one of the others goes anywhere. A dead door counted as a way on: the Hall
        // of Thieves has the way back and a door that leads nowhere, so bouncing once struck
        // off the way back, the dead door was struck off next, and all three agents wandered
        // their rooms for over an hour with no door at all.
        // Nor does a door into somewhere that keeps killing it, which is struck off too.
        boolean anyLeadsOn = onward.stream().anyMatch(door -> !known
                .destinationOf(KnownWorld.portalRef(mapId, door.name()))
                .map(to -> KnownWorld.NOWHERE.equals(to) || killingGrounds.contains(to)).orElse(false));
        return anyLeadsOn ? onward : portals;
    }

    /**
     * Whether the first step from here towards somewhere is the door back to where it just
     * came from, or there is no way there from here at all. A ride, or waiting to be carried,
     * is never the way back.
     */
    private boolean wayOnGoesBack(Mind mind, String here, String to) {
        return cameFrom != null && wayOnLeadsInto(knownWorld(mind), here, to, cameFrom);
    }

    /**
     * Whether the first step from one map towards somewhere is a door into {@code into}, or
     * there is no way there at all.
     */
    private static boolean wayOnLeadsInto(KnownWorld known, String from, String to, String into) {
        KnownWorld.Hop hop = known.reachableFrom(from, Set.of()).get(to);
        if (hop == null || hop.firstDoor() == null) {
            return true;
        }
        if (KnownWorld.isRide(hop.firstDoor()) || KnownWorld.isCarried(hop.firstDoor())) {
            return false;
        }
        return known.exitTo(from, hop.firstDoor()).map(into::equals).orElse(true);
    }

    /**
     * Whether the door back to where it came from is nonetheless the way on: the first door
     * towards where it is going, or to where the ticket for the way is sold, with the way on
     * from over there not leading straight back here.
     */
    private boolean doorBackIsTheWayOn(KnownWorld known, String here, String doorTo) {
        if (fareMap != null && fareMap.equals(doorTo)) {
            return true;        // the ticket is sold through there; it buys it on arrival
        }
        if (destination == null || destination.equals(here)) {
            return false;
        }
        Optional<String> firstDoor = Optional.ofNullable(known.reachableFrom(here, Set.of()).get(destination))
                .map(KnownWorld.Hop::firstDoor);
        if (firstDoor.isEmpty() || !firstDoor.flatMap(door -> known.exitTo(here, door)).map(doorTo::equals).orElse(false)) {
            return false;
        }
        return doorTo.equals(destination) || !wayOnLeadsInto(known, doorTo, destination, here);
    }

    /** The last few maps entered, to notice going back and forth. */
    private final java.util.ArrayDeque<Integer> recentMaps = new java.util.ArrayDeque<>();

    /** Whether the last four maps entered alternate between two. */
    boolean bouncing() {
        if (recentMaps.size() < 4) {
            return false;
        }
        Integer[] maps = recentMaps.toArray(new Integer[0]);
        int n = maps.length;
        return !maps[n - 1].equals(maps[n - 2]) && maps[n - 1].equals(maps[n - 3])
                && maps[n - 2].equals(maps[n - 4]);
    }

    /**
     * What else was on the table, for the trace.
     *
     * The format has carried a {@code considered} field since the beginning and it was always
     * empty, because a ladder has nothing to say about the rungs it never reached. Scores do:
     * this is the line that would have made "eighty-eight per cent of decisions went on
     * fighting" obvious on sight rather than after a behavioural sample.
     */
    private static List<String> roadsNotTaken(List<Choice> choices, Choice taken) {
        return choices.stream()
                .filter(choice -> choice != taken)
                .sorted(Comparator.comparingDouble(Choice::score).reversed())
                .map(choice -> choice.kind() + "=" + Math.round(choice.score() * 100) / 100.0)
                .toList();
    }

    /** A quest the agent has started and an NPC in sight who can take it back. */
    private record Errand(int questId, WorldModel.Entity npc) {
    }

    private Optional<Errand> errandFor(WorldModel world, Set<Integer> started) {
        if (started.isEmpty()) {
            return Optional.empty();
        }
        Set<String> waiting = waitingOnUs;
        return world.visibleNpcs().stream()
                // Somebody waiting for the agent to do what they asked is not somebody to
                // offer the quest to yet: Roger asks for his apple to be eaten first.
                .filter(npc -> !waiting.contains("npc:" + npc.typeId()))
                .flatMap(npc -> QuestBoard.endedBy(npc.typeId()).stream()
                        .filter(started::contains)
                        .filter(this::offWorriedCooldown)
                        .filter(questId -> !givenUpAtThisLevel(questId, world.level()))
                        .map(questId -> new Errand(questId, npc)))
                .min(Comparator.comparingInt(Errand::questId));
    }

    /**
     * Times each quest has been offered back without being taken, at the level it was last
     * offered at. Some quests are never finished by turning up - a medal that counts kills,
     * something wanting items the agent has never seen - and offering them back on a cooldown
     * had Agent2 walking to the same NPC hundreds of times an hour and nowhere else.
     */
    private final Map<Integer, int[]> handInsAtLevel = new HashMap<>();

    /** Offers back at one level before a quest waits for the agent to grow. */
    private static final int HAND_IN_TRIES = 3;

    private boolean givenUpAtThisLevel(int questId, int level) {
        int[] tried = handInsAtLevel.get(questId);
        // Given up on, it stays given up on for a few levels, not one: the medal quests are
        // handed in to somebody who only ever says the ranking is unavailable, and a Bandit that
        // was not levelling walked back to try each of a dozen of them again and again.
        return tried != null && level - tried[1] < GIVE_UP_FOR_LEVELS && tried[0] >= HAND_IN_TRIES;
    }

    private static final int GIVE_UP_FOR_LEVELS = 5;

    /**
     * Steps spent walking back to somebody to hand quests in without ever getting to offer one.
     *
     * The walk counts as an offer once it has gone on long enough. Agent2 spent twenty minutes
     * in Lith Harbor walking towards the one it owed and back to the cab, 1,800 times, and
     * offered the quest seven times; the score for going back rises with every decision it is
     * not done, so a walk that never arrives was never given up.
     */
    private final Map<Integer, Integer> walksBack = new HashMap<>();

    /** Steps of walking back that count as one offer not taken. */
    static final int WALK_BACK_TRIES = 120;

    private void walkedBackTo(int npc, Set<Integer> started, int level) {
        if (walksBack.merge(npc, 1, Integer::sum) < WALK_BACK_TRIES) {
            return;
        }
        walksBack.remove(npc);
        // Every quest it was walking back with, not the first: the medal NPC in Lith Harbor
        // takes a dozen back, and giving them up one at a time is a dozen walks.
        for (int questId : QuestBoard.endedBy(npc)) {
            if (started.contains(questId)) {
                lastHandIn.put(questId, decisionsMade);
                handInsAtLevel.merge(questId, new int[] {1, level},
                        (was, now) -> was[1] == now[1] ? new int[] {was[0] + 1, was[1]} : now);
            }
        }
    }

    private boolean offWorriedCooldown(int questId) {
        Integer last = lastHandIn.get(questId);
        return last == null || decisionsMade - last >= HAND_IN_COOLDOWN;
    }

    /**
     * Which quests it thinks it has going, read from its own beliefs rather than a separate
     * ledger - the agent acts on what it believes, and "quest:N state 1" is a belief it
     * formed by watching the quest start.
     */
    /** NPCs waiting for the agent to finish doing what they asked. */
    private Set<String> waitingOnUs = Set.of();

    static Set<String> waitingOn(Mind mind) {
        Set<String> waiting = new HashSet<>();
        for (Belief belief : mind.semantic().liveBeliefs()) {
            if (belief.predicate().equals("waiting_on") && !belief.object().equals("nothing")) {
                waiting.add(belief.subject());
            }
        }
        return waiting;
    }

    private static Set<Integer> startedQuests(Mind mind) {
        Set<Integer> started = new HashSet<>();
        for (Belief belief : mind.semantic().liveBeliefs()) {
            if (belief.predicate().equals("state") && belief.object().equals("1")
                    && belief.subject().startsWith("quest:")) {
                try {
                    started.add(Integer.parseInt(belief.subject().substring(6)));
                } catch (NumberFormatException ignored) {
                    // not a quest ref after all
                }
            }
        }
        return started;
    }

    private static List<String> options() {
        return List.of("PickUp", "Attack", "TalkTo", "StartQuest", "CompleteQuest",
                "MoveTo", "EnterPortal", "Wait");
    }

    @Override
    public void rethink() {
        gaveUpOn.clear();
        doorsAwaitingVerdict.clear();
        doorInMind = null;
        committedPortal = null;
        destination = null;
        destinationFromModel = false;
        wanderingTo = null;
        recentMaps.clear();
        cameFrom = null;
        greetedAt.clear();
        arrived();
    }

    @Override
    public String name() {
        return "reflex:" + disposition.name();
    }

    /**
     * Picks a door, preferring the ones that lead somewhere new.
     *
     * Three tiers, in order: a door never taken from here, a door known to lead somewhere this
     * agent has never been, and finally anything at all. That ordering is the whole of the
     * urge to explore - no map of the world, no notion of where it ought to go, just a
     * preference for doors whose far side it cannot yet describe. An agent that has walked
     * every door in a map and found nothing new will still leave, because the last tier keeps
     * it moving.
     */
    /** Lets a test say where the agent walked in, which is otherwise set on a map change. */
    void cameInAt(Point where) {
        this.arrivedAt = where;
    }

    /** Visible for testing: how many doors are still waiting to be judged. */
    int doorsAwaitingVerdict() {
        return doorsAwaitingVerdict.size();
    }

    /** Visible for testing: which door the agent would set off for. */
    WorldModel.PortalTarget pickDoor(List<WorldModel.PortalTarget> portals, Mind mind, int mapId,
                                     String selfRef) {
        return chooseDoor(portals, mind, mapId, selfRef);
    }

    private WorldModel.PortalTarget chooseDoor(List<WorldModel.PortalTarget> portals, Mind mind,
                                               int mapId, String selfRef) {
        if (portals.isEmpty()) {
            return null;
        }
        KnownWorld known = knownWorld(mind)
                .standingAt(KnownWorld.mapRef(mapId), standingAt);
        portals = notBackIfBouncing(portals, known, mapId);
        Set<String> beenThere = mapsVisited(mind);
        Set<String> companionsAre = companionMaps(mind, mapId, selfRef);

        List<WorldModel.PortalTarget> towardsCompany = new ArrayList<>();
        List<WorldModel.PortalTarget> untried = new ArrayList<>();
        List<WorldModel.PortalTarget> towardsSomewhereNew = new ArrayList<>();
        List<WorldModel.PortalTarget> worthTrying = new ArrayList<>();
        List<WorldModel.PortalTarget> intoDanger = new ArrayList<>();
        List<WorldModel.PortalTarget> didNothing = new ArrayList<>();
        doorOutOfThePocket = false;
        for (WorldModel.PortalTarget portal : portals) {
            Optional<String> leadsTo =
                    known.destinationOf(KnownWorld.portalRef(mapId, portal.name()));
            if (leadsTo.filter(NOWHERE::equals).isPresent()) {
                didNothing.add(portal);
                continue;       // tried it, nothing happened, not trying it again
            }
            // Nor into somewhere that keeps killing it, by any tier. Routing avoided it and the
            // last resort did not: with nothing better to do, the agent took the door it had
            // died beyond twelve times, and died there twice more.
            if (leadsTo.filter(killingGrounds::contains).isPresent()) {
                intoDanger.add(portal);
                continue;
            }
            worthTrying.add(portal);
            // Somewhere new is tested before company, so a door that is both counts as new.
            // The other way round, a companion standing in a map this agent had never seen
            // turned the most interesting door on the map into the lowest-ranked one.
            if (leadsTo.isEmpty()) {
                untried.add(portal);
            } else if (!beenThere.contains(leadsTo.get())) {
                towardsSomewhereNew.add(portal);
            } else if (companionsAre.contains(leadsTo.get())) {
                towardsCompany.add(portal);
            }
        }

        // The last resort is every door still worth trying, not every door there is. Falling
        // back to the full list handed the duds straight back, which is how an agent walked
        // into the same dead tutorial portal fifty-two times while believing it led nowhere.
        if (worthTrying.isEmpty() && !intoDanger.isEmpty() && strandedHere && recoveredFromDying()) {
            // Every way out on foot leads somewhere that killed it, and there is nothing here
            // to do. Through, then, rather than wait here for somebody to offer passage.
            whyThisDoor = "the only way on is through somewhere that killed you";
            return onwardOf(intoDanger);
        }
        if (worthTrying.isEmpty() && !intoDanger.isEmpty()) {
            // Every way out leads somewhere that killed it - but if one is the way to where it
            // has to go, that is the door. Places offers a route through danger only for what
            // it must do or when there is nothing else, and a Bowman with no bow in Sleepywood
            // was offered the bow shop and then shown no door to it, and wandered.
            String here = KnownWorld.mapRef(mapId);
            Optional<WorldModel.PortalTarget> through = towardsDestination(known, here, intoDanger, mind, mapId);
            if (through.isPresent()) {
                return through.get();
            }
        }
        if (walkingOut) {
            WorldModel.PortalTarget out = wayOutOfThePocket(known, portals, untried, didNothing, mapId);
            if (out != null) {
                doorOutOfThePocket = true;
                return out;
            }
        }
        if (worthTrying.isEmpty()) {
            return null;        // no way out of here that works; get on with what is here
        }

        // An unopened door in this very room beats any plan, because it is the cheapest
        // possible way to learn something and the plan would only be a longer way round to
        // an equivalent door.
        // Unless the model chose where to go: it was shown this room's doors and every place
        // worth going, and picked. An unopened door here is still there on the way back.
        // Nor when it has somewhere it must be: a Bowman off to buy the bow it lacked kept
        // stopping for every unopened door between it and the shop.
        if (!untried.isEmpty() && !(destinationFromModel && destination != null) && !somewhereToBe()) {
            whyThisDoor = "untried " + untried.size() + "/" + portals.size();
            return onwardOf(untried);
        }

        // Nothing unopened here. This is the moment three separate orderings of the tiers
        // below all failed at: every door in the room leads somewhere the agent has been, so
        // whichever it picks it is going round its own loop again. An agent spent hours like
        // this inside nine maps, one of which it had visited and left by the door it came in
        // - and the door it never opened there was the way off the island.
        //
        // So stop choosing between the doors in this room and ask a larger question: where
        // is the edge of what I know, and which way is it from here? The answer is a walk
        // several maps long, and only its first step is taken now; the rest is re-derived on
        // arrival, which is the honest way for something that learns as it walks to hold a
        // plan. An errand - an NPC that named a price this agent can now pay - outranks
        // curiosity, because it is the one journey with a known reward at the end of it.
        // Four reasons to travel, ordered by what each could change rather than by how
        // certain it is: an NPC whose price the agent can now pay, a door nobody has opened,
        // somebody it has never spoken to, and somewhere it remembers something living.
        //
        // Strangers outrank monsters because of the difference in what they can do for an
        // agent. Another snail is calories. A stranger might be holding the only way off the
        // island - which is literally the case here: both agents remembered NPCs in
        // Southperry, had never met the one who sells passage, and had no reason to go back
        // there, since nothing was unopened and no monsters were remembered in that map.
        String here = KnownWorld.mapRef(mapId);
        Optional<WorldModel.PortalTarget> towardsDestination =
                towardsDestination(known, here, portals, mind, mapId);
        if (towardsDestination.isPresent()) {
            return towardsDestination.get();
        }
        // The way on is somebody's ride, not a door: no door is the way, so none is taken.
        // A last resort here walks away from the ride. Agent3's best place was the Ant Tunnel,
        // by the VIP cab in Ellinia; with a quest to hand in to somebody else in Ellinia the
        // cab was not to be asked yet, so it took the last-resort doors instead - the Magic
        // Library, the field west and back - for six hours, and neither handed in nor rode.
        if (rideIsTheWay) {
            noteHeldFor(destination);
            return null;
        }
        heldForTheWayTo = null;

        // No route either: the agent has opened every door it has ever seen, or the one it
        // wants is not in this room. Back to picking the least stale door here - but not
        // back into a room it has already seen all of. A shop entrance is a door that works
        // and leads somewhere it has been, which is exactly what the last resort settles
        // for, so an agent with nothing better to do would step into a shop, step out, and
        // do it again for hours. It did, in two different towns.
        List<WorldModel.PortalTarget> notBackIntoARoom = worthTrying.stream()
                .filter(portal -> known
                        .destinationOf(KnownWorld.portalRef(mapId, portal.name()))
                        .map(destination -> !known.isSpentRoom(destination))
                        .orElse(true))
                .toList();
        List<WorldModel.PortalTarget> lastResort =
                notBackIntoARoom.isEmpty() ? worthTrying : notBackIntoARoom;
        // And not straight back the way it came, while there is any other way. With nothing
        // worth going to, the last resort took the door it had just come through, and then did
        // the same from the other side: Sleepywood and the room beside it, back and forth.
        List<WorldModel.PortalTarget> notBack = lastResort.stream()
                .filter(portal -> cameFrom == null || !known
                        .destinationOf(KnownWorld.portalRef(mapId, portal.name()))
                        .map(cameFrom::equals).orElse(false))
                .toList();
        if (!notBack.isEmpty()) {
            lastResort = notBack;
        }
        List<WorldModel.PortalTarget> preferred = !towardsSomewhereNew.isEmpty()
                ? towardsSomewhereNew
                : !lastResort.isEmpty() ? lastResort : towardsCompany;
        whyThisDoor = (preferred == towardsSomewhereNew ? "somewhere new"
                : preferred == towardsCompany ? "company"
                : preferred == notBackIntoARoom ? "not a room again" : "last resort")
                + " " + preferred.size() + "/" + portals.size();
        return onwardOf(preferred);
    }

    /**
     * The way out of a pocket of maps, when nothing else gets it to its calling: a door here it
     * has never opened, else the first door towards the nearest one, else a door here that once
     * did nothing, tried once more - it may only have been out of reach.
     */
    private WorldModel.PortalTarget wayOutOfThePocket(KnownWorld known, List<WorldModel.PortalTarget> portals,
                                                      List<WorldModel.PortalTarget> untried,
                                                      List<WorldModel.PortalTarget> didNothing, int mapId) {
        String cutOff = cutOffFrom.iterator().next();
        if (!untried.isEmpty()) {
            whyThisDoor = "never opened, cut off from " + cutOff;
            return onwardOf(untried);
        }
        Optional<KnownWorld.Route> frontier = known.routeToNearestUnopenedDoor(KnownWorld.mapRef(mapId));
        if (frontier.isPresent()) {
            Optional<WorldModel.PortalTarget> door = portals.stream()
                    .filter(portal -> portal.name().equals(frontier.get().firstDoor()))
                    .findFirst();
            if (door.isPresent()) {
                whyThisDoor = "towards a door never opened in " + frontier.get().towards() + ", "
                        + frontier.get().hops() + " maps off, cut off from " + cutOff;
                return door.get();
            }
        }
        for (WorldModel.PortalTarget door : didNothing) {
            if (retriedWhileCutOff.add(KnownWorld.portalRef(mapId, door.name()))) {
                whyThisDoor = "did nothing once, cut off from " + cutOff;
                return door;
            }
        }
        return null;
    }

    /**
     * Somewhere along this floor to walk to, kept until reached or given up on.
     *
     * Carries on in the direction it was going, and turns round at the end of the floor
     * rather than at random - which is what makes it look like walking about rather than
     * pacing on the spot.
     */
    private Point wanderTarget(WorldModel world, Point self) {
        boolean arrived = wanderingTo != null && Math.abs(wanderingTo.x - self.x) < 8;
        boolean tooLong = decisionsMade - wanderingSince > WANDER_PATIENCE;
        if (wanderingTo != null && !arrived && !tooLong) {
            return wanderingTo;
        }
        int map = world.mapId();
        int west = agents.world.Navigator.floorEnd(map, self, -1).orElse(self.x - WANDER_STEP);
        int east = agents.world.Navigator.floorEnd(map, self, 1).orElse(self.x + WANDER_STEP);
        int room = wanderDirection > 0 ? east - self.x : self.x - west;
        if (room < WANDER_MIN / 2 || arrived && random.nextInt(4) == 0) {
            wanderDirection = -wanderDirection;     // the end of the floor, or a change of mind
        }
        int distance = WANDER_MIN + random.nextInt(WANDER_MAX - WANDER_MIN);
        int x = Math.max(west, Math.min(east, self.x + wanderDirection * distance));
        // At the floor's own height there, or a wander up a hill aimed underground.
        wanderingTo = new Point(x, agents.world.Navigator.heightAlongFloor(map, self, x).orElse(self.y));
        wanderingSince = decisionsMade;
        return wanderingTo;
    }

    /**
     * The first door towards wherever the agent is going, choosing somewhere if it is going
     * nowhere yet.
     *
     * A destination is kept until it is reached, until it has taken too long, or until the
     * way there stops being in this room. Only then is a new one chosen - which is what stops
     * each map re-arguing the journey.
     */
    private Optional<WorldModel.PortalTarget> towardsDestination(
            KnownWorld known, String here, List<WorldModel.PortalTarget> portals, Mind mind, int mapId) {
        rideIsTheWay = false;
        // For the ticket the way on takes, first, from wherever it is sold.
        if (fareMap != null) {
            Optional<WorldModel.PortalTarget> door = firstDoorTo(known, here, fareMap, portals);
            if (door.isPresent()) {
                whyThisDoor = "for the ticket the way on takes, sold in " + fareMap;
                return door;
            }
        }
        if (destination != null && decisionsMade - destinationSince > DESTINATION_PATIENCE) {
            destination = null;
        }
        // Going for its calling, somewhere else it set off for can wait.
        // Going back to its trainer counts too: that sets where it is sent, not an errand's map,
        // and a Warrior due its second job kept on to the Nautilus' unopened doors for it.
        String callingTo = errandMap != null ? errandMap : sentMap;
        if (destination != null && jobAdvancementPending() && callingTo != null && !callingTo.equals(destination)) {
            destination = null;
        }
        if (destination != null) {
            // Judged on the map of the world as it is, not as seen from where it stands: from
            // the foot of a shaft whose way up is out of reach, the way round is down a level
            // and back up - into the foot of this same shaft.
            if (doorHereOutOfReach(knownWorld(mind), here, destination, portals, mapId)) {
                rideIsTheWay = true;        // as with a ride: no other door is the way
                return Optional.empty();
            }
            Optional<WorldModel.PortalTarget> door = firstDoorTo(known, here, destination, portals);
            if (door.isPresent()) {
                whyThisDoor = "heading for " + destination
                        + (destinationFromModel ? " (model's choice)" : "") + ": " + destinationWhy;
                return door;
            }
            if (rideFirst(known, here, destination)) {
                rideIsTheWay = true;
                return Optional.empty();    // the way there is somebody's ride, not a door
            }
            destination = null;         // no longer a way there from here
        }
        List<Places.Place> worthGoing = places(known, here, mind).stream()
                .filter(place -> decisionsMade - setAsideAt.getOrDefault(place.map(), Integer.MIN_VALUE / 2) >= SET_ASIDE_FOR)
                .toList();
        if (!worthGoing.isEmpty() && doorHereOutOfReach(knownWorld(mind), here, worthGoing.get(0).map(), portals, mapId)) {
            setOffFor(worthGoing.get(0).map(), String.join(", ", worthGoing.get(0).reasons()), false);
            rideIsTheWay = true;
            return Optional.empty();
        }
        for (Places.Place place : worthGoing) {
            if (KnownWorld.isRide(place.firstDoor())) {
                // The way there starts with somebody's ride. Skipping it for the best place a
                // door leads to sent a Magician-to-be to Kerning City and the Nautilus, past
                // the cab that goes to Lith Harbor and the Magician's statue.
                setOffFor(place.map(), String.join(", ", place.reasons()), false);
                rideIsTheWay = true;
                return Optional.empty();
            }
            Optional<WorldModel.PortalTarget> door = portals.stream()
                    .filter(portal -> portal.name().equals(place.firstDoor()))
                    .findFirst();
            if (door.isEmpty()) {
                continue;
            }
            setOffFor(place.map(), String.join(", ", place.reasons()), false);
            whyThisDoor = "heading for " + place.map() + ", " + place.hops() + " maps off: "
                    + destinationWhy;
            return door;
        }
        return Optional.empty();
    }

    /**
     * Whether the way to where it is going starts with somebody's ride, or with a door of this
     * map it cannot get to just now - either way, not with any door it could take instead.
     */
    private boolean rideIsTheWay;

    /**
     * Whether the way somewhere starts with a door of this very map that cannot be walked to
     * from here just now. The Cave of Evil Eye's levels are shafts, entered at the foot and left
     * by a door at the top up a rope the Evil Eyes knock you off; with that rope set aside, the
     * door that could be reached was the one back down, and Agent2 went down and up between two
     * levels all night. Better to stay and fight until the rope is worth another try.
     */
    private static boolean doorHereOutOfReach(KnownWorld known, String here, String to,
                                              List<WorldModel.PortalTarget> reachable, int mapId) {
        KnownWorld.Hop hop = known.reachableFrom(here, Set.of()).get(to);
        if (hop == null || hop.firstDoor() == null || KnownWorld.isRide(hop.firstDoor())) {
            return false;
        }
        boolean aDoorHere = agents.world.MapGeometry.usablePortalsIn(mapId).stream()
                .anyMatch(portal -> portal.name().equals(hop.firstDoor()));
        return aDoorHere && reachable.stream().noneMatch(portal -> portal.name().equals(hop.firstDoor()));
    }

    /**
     * Whether the way to somewhere starts with somebody's ride - or with waiting to be carried,
     * which is no door either, and no reason to give up going.
     */
    private static boolean rideFirst(KnownWorld known, String here, String to) {
        KnownWorld.Hop hop = known.reachableFrom(here, Set.of()).get(to);
        return hop != null && (KnownWorld.isRide(hop.firstDoor()) || KnownWorld.isCarried(hop.firstDoor()));
    }

    private Optional<WorldModel.PortalTarget> firstDoorTo(KnownWorld known, String here, String to,
                                                           List<WorldModel.PortalTarget> portals) {
        // Around the places that keep killing it, not through them.
        KnownWorld.Hop around = known.reachableFrom(here, killingGrounds).get(to);
        // Only reachable through danger, when that is all there is.
        KnownWorld.Hop hop = around != null ? around : known.reachableFrom(here, Set.of()).get(to);
        if (hop == null || hop.firstDoor() == null) {
            return Optional.empty();
        }
        return portals.stream().filter(portal -> portal.name().equals(hop.firstDoor())).findFirst();
    }

    /** The map it was in before this one, so the last resort does not simply go back. */
    private String cameFrom;

    /** Maps not to pass through, as of this decision. */
    private Set<String> killingGrounds = Set.of();

    /** How many deaths it remembers in all, to notice a new one. */
    private int deathsRemembered = -1;

    private void setOffFor(String map, String why, boolean fromModel) {
        destination = map;
        destinationWhy = why;
        destinationFromModel = fromModel;
        destinationSince = decisionsMade;
    }

    private List<Places.Place> places(KnownWorld known, String here, Mind mind) {
        Map<String, Double> justBeen = new HashMap<>();
        reachedAsDestination.forEach((map, at) -> {
            double left = 1.0 - (double) (decisionsMade - at) / JUST_BEEN_FOR;
            if (left > 0) {
                justBeen.put(map, left);
            }
        });
        Set<String> avoid = new HashSet<>(strandedBy(mind));
        avoid.addAll(doesNotAnswer(mind));
        int level = levelOf(mind);
        Places.Facts facts = new Places.Facts(here, visitsTo(mind), errandMap,
                worthHearingAgain(known), avoid, justBeen, shopMaps, sentMap, sentWhy,
                deathsNearLevel(mind, level), level, huntedAt(mind), expectedRates, rateHere,
                levellingStalled ? passageMaps(mind) : Set.of());
        return Places.worthGoing(known, facts, weights(seekingACalling(mind)), recoveredFromDying());
    }

    /**
     * What each reason to travel is worth to this agent.
     *
     * An errand first, a door nobody has opened next, then strangers, then the rest: the
     * order the rules used to be asked in, now as sizes rather than turns, so enough of a
     * lesser reason can outweigh a greater one and the whole lot is paid for by distance.
     * A fighter weighs a hunting ground far more heavily; a curious agent weighs strangers.
     */
    private Places.Weights weights(boolean seekingACalling) {
        // Levelling, somewhere to hunt outweighs somewhere new: three agents spent half their
        // time walking between towns, drawn by Kerning City's twelve unopened doors.
        // Unless levelling has stalled on foot: then hunting what it can walk to is what has
        // stopped working, and somewhere new or somebody's offer is the way on.
        boolean levelling = shortOfStats && !levellingStalled;
        // Nor is somewhere new worth less while levelling when nowhere to hunt is known at all:
        // finding a hunting ground is what levelling needs first.
        double exploring = levelling && huntingKnownOnFoot && !jobAdvancementPending() ? LEVELLING_EXPLORE : 1;
        return new Places.Weights(
                2.0 * exploring,                            // a door never opened
                (1.2 + disposition.curiosity() * 0.6        // somebody never spoken to,
                        + (seekingACalling ? 2.0 : 0))      // who might be the one to train it
                        * (levelling && !seekingACalling ? LEVELLING_STRANGERS : 1),  // a little less when levels are what it needs
                0.8 * (levellingStalled ? STALLED_TALK : levelling ? LEVELLING_TALK : 1),  // somebody worth hearing again
                3.0,                                        // somebody owed a visit
                3.5,                                        // a shop, when the bag is full
                (0.4 + disposition.aggression() * 1.2)      // something to hunt,
                        * (shortOfMoney || levelling ? MONEY_MAKES_HUNTING : 1),  // and much more when broke or short of a calling
                1.5 * exploring,                            // somewhere never stood in
                0.3,                                        // the less visited, the better
                0.35,                                       // each door of walking
                1.0,                                        // a room already seen all of
                1.0,                                        // just went there: wipes its reasons, for now
                2.0,                                        // each death there, at about this level
                levellingStalled ? STALLED_PASSAGE : 0);    // somebody offering passage, once stalled
    }

    /**
     * What somebody offering passage somewhere new is worth, once levelling has stalled on foot:
     * enough to outweigh ten maps of walking, which is about how far Ellinia Station is from
     * the caves the agents in their forties hunt in.
     */
    private static final double STALLED_PASSAGE = 8.0;

    /**
     * Where a person told it to go and take passage from - "self told_to_travel_from map:M",
     * told through the control API - for as long as it has not reached Ossyria. Agents levelling
     * well on Victoria Island never count as stalled, so nothing else sends them to the boat.
     */
    private static String travelOrder(Mind mind, int mapId) {
        if (mapId >= OSSYRIA_FROM && mapId < OSSYRIA_TO) {
            return null;        // there: the order is carried out
        }
        String order = null;
        for (Belief belief : mind.semantic().liveBeliefs()) {
            if (belief.subject().equals("self") && belief.predicate().equals(TOLD_TO_TRAVEL_FROM)) {
                order = belief.object();
            }
        }
        return order;
    }

    /** The predicate of a travel order, as told: "self told_to_travel_from map:101000300". */
    public static final String TOLD_TO_TRAVEL_FROM = "told_to_travel_from";

    private static final int OSSYRIA_FROM = 200_000_000;
    private static final int OSSYRIA_TO = 300_000_000;

    /**
     * Notes being held where it is for want of the way on - a ride not to be asked yet, a door
     * of this map it cannot reach - and, held too long, sets that destination aside for a
     * while. Agent2 stood in Orbis' tunnel to the Ellinia boat with nothing to do, held for a
     * ride it was not asking for; Agent3 at the foot of a rope it was knocked off every ten
     * minutes. Waiting is right for a while, and wrong for ever.
     */
    private void noteHeldFor(String to) {
        if (to == null) {
            return;
        }
        if (!to.equals(heldForTheWayTo)) {
            heldForTheWayTo = to;
            heldSince = decisionsMade;
        } else if (decisionsMade - heldSince > HELD_TOO_LONG && !to.equals(travelOrder)) {
            setAsideAt.put(to, decisionsMade);
            destination = null;
            heldForTheWayTo = null;
        }
    }

    private String heldForTheWayTo;
    private int heldSince;
    private final Map<String, Integer> setAsideAt = new HashMap<>();
    private static final int HELD_BEFORE_SCROLL = 100;
    private static final int HELD_TOO_LONG = 400;
    private static final int SET_ASIDE_FOR = 1500;

    /** Where it was told to go and take passage from, or null. */
    private String travelOrder;

    /**
     * Whether a return scroll saves a good part of the walk to where it was told to go. Agent1
     * and Agent2, told to take the boat from Ellinia, were in the Cave of Evil Eye nineteen maps
     * away, up ropes the Evil Eyes knocked them off; the scroll goes to Sleepywood, eight maps
     * from the station. Not asked again for a while after it said yes, whether or not it was
     * read - an agent with no scroll would otherwise ask every step.
     */
    private boolean scrollSavesTheWalk(Mind mind, int mapId, String to) {
        return scrollSavesTheWalk(mind, mapId, to, SCROLL_SAVES);
    }

    private boolean scrollSavesTheWalk(Mind mind, int mapId, String to, int savesAtLeast) {
        if (decisionsMade - scrollReadAt < SCROLL_AGAIN) {
            return false;
        }
        // Worked out now and then, not every step: it walks the whole map of the world twice.
        if (decisionsMade - scrollWeighedAt < SCROLL_WEIGHED_EVERY && mapId == scrollWeighedIn) {
            return scrollWeighed;
        }
        scrollWeighedAt = decisionsMade;
        scrollWeighedIn = mapId;
        scrollWeighed = false;
        int town = agents.world.MapGeometry.returnTownOf(mapId);
        if (town <= 0) {
            return false;
        }
        KnownWorld known = knownWorld(mind);
        KnownWorld.Hop fromHere = known.reachableFrom(KnownWorld.mapRef(mapId), Set.of()).get(to);
        KnownWorld.Hop fromTown = KnownWorld.mapRef(town).equals(to) ? new KnownWorld.Hop(0, null)
                : known.reachableFrom(KnownWorld.mapRef(town), Set.of()).get(to);
        scrollWeighed = fromTown != null && (fromHere == null || fromHere.hops() - fromTown.hops() >= savesAtLeast);
        return scrollWeighed;
    }

    /**
     * Told by the agent that it read the scroll. Only then is it left alone for a while: asked
     * before the bag had been shown after logging in, an agent that held two scrolls was told
     * not to ask again for six hundred decisions, and read neither.
     */
    @Override
    public void readTheScroll() {
        scrollReadAt = decisionsMade;
        scrollIsQuicker = false;
        scrollForARide = false;
        bouncedFor = 0;
    }

    private boolean scrollIsQuicker;
    /** Map changes in a row that were back and forth between the same two maps. */
    private int bouncedFor;
    private static final int BOUNCES_BEFORE_SCROLL = 8;
    private int scrollReadAt = Integer.MIN_VALUE / 2;
    private int scrollWeighedAt = Integer.MIN_VALUE / 2;
    private int scrollWeighedIn = -1;
    private boolean scrollWeighed;
    private static final int SCROLL_WEIGHED_EVERY = 50;
    private static final int SCROLL_AGAIN = 600;
    private static final int SCROLL_SAVES = 5;

    @Override
    public boolean readAReturnScroll() {
        return scrollIsQuicker || (scrollForARide && decisionsMade - scrollReadAt >= SCROLL_AGAIN);
    }

    /**
     * Sent across a sea for its job with nobody in reach to ask for the ride, and no walk it
     * knows of back to town, where the people with rides stand: the scroll is the way out. All
     * three agents due their third job were in pockets of a few maps they knew no door out of -
     * Agent1 in two of Orbis's Cloud Parks, Agent2 in El Nath's Dead Mine, Agent3 in Sleepy
     * Dungeon - and hunted there for hours with the errand set and nothing to act on.
     */
    private boolean scrollForARide;

    /**
     * Cut off from its calling with nobody to ask for a ride and no scroll to read: it walks
     * out, by doors it has never opened, before it levels. With the errand set and nothing to
     * act on, all three agents due their third job hunted in their pockets for days, past the
     * one door in each they had never been through.
     */
    private boolean walkingOut;

    /** Whether the door in mind is one of those. */
    private boolean doorOutOfThePocket;

    /** Doors that once did nothing, tried again while walking out: each once a spell. */
    private final Set<String> retriedWhileCutOff = new HashSet<>();

    private boolean townOutOfReach(Mind mind, int mapId) {
        if (decisionsMade - townWeighedAt < SCROLL_WEIGHED_EVERY && mapId == townWeighedIn) {
            return townWeighed;
        }
        townWeighedAt = decisionsMade;
        townWeighedIn = mapId;
        int town = agents.world.MapGeometry.returnTownOf(mapId);
        townWeighed = town > 0 && town != mapId
                && !knownWorld(mind).reachableFrom(KnownWorld.mapRef(mapId), Set.of())
                        .containsKey(KnownWorld.mapRef(town));
        return townWeighed;
    }

    private int townWeighedAt = Integer.MIN_VALUE / 2;
    private int townWeighedIn = -1;
    private boolean townWeighed;

    /**
     * Whoever offers passage, where it was told to take it, is asked again within the minute:
     * the boat to Orbis boards for four minutes in fifteen, and a greeting held off for the
     * usual while misses the window.
     */
    private boolean passageAskedAgain(int npcId, int greetedAt) {
        return travelOrder != null && decisionsMade - greetedAt >= PASSAGE_ASK_AGAIN
                && passageNpcs.contains(npcId);
    }

    private static final int PASSAGE_ASK_AGAIN = 60;

    /** Who offers passage, as of the last decision. */
    private Set<Integer> passageNpcs = Set.of();

    /**
     * Where somebody stands who has offered passage, in so many words, and whose passage has
     * never been taken - so where it goes is somewhere it has never been.
     */
    private static Set<String> passageMaps(Mind mind) {
        Set<String> offering = new HashSet<>();
        Set<String> taken = new HashSet<>();
        for (Belief belief : mind.semantic().liveBeliefs()) {
            if (belief.predicate().equals(OFFERS_PASSAGE)) {
                offering.add(belief.subject());
            } else if (belief.predicate().equals("takes_you_to")) {
                taken.add(belief.subject());
            }
        }
        offering.removeAll(taken);
        Set<String> maps = new HashSet<>();
        for (String npc : offering) {
            lastSeenIn(mind, npc).ifPresent(maps::add);
        }
        return maps;
    }

    /** The predicate an offer of passage is written down under. */
    public static final String OFFERS_PASSAGE = "offers_passage";

    private boolean offersPassage(Mind mind, int npcId) {
        String who = "npc:" + npcId;
        return mind.semantic().liveBeliefs().stream()
                .anyMatch(b -> b.subject().equals(who) && b.predicate().equals(OFFERS_PASSAGE));
    }

    /**
     * Whether this is a beginner old enough to be taken on by somebody and not yet taken on.
     *
     * Such a character has one thing to find that it cannot find by fighting, and it is a
     * person: two agents reached levels 18 and 27 without a job because nothing in how they
     * chose where to go cared more about meeting people than it did at level one.
     */
    private static boolean seekingACalling(Mind mind) {
        String job = null;
        int level = 0;
        for (Belief belief : mind.semantic().liveBeliefs()) {
            if (!belief.subject().equals("self")) {
                continue;
            }
            if (belief.predicate().equals("job")) {
                job = belief.object();
            } else if (belief.predicate().equals("level")) {
                try {
                    level = Integer.parseInt(belief.object());
                } catch (NumberFormatException ignored) {
                    // not a number
                }
            }
        }
        return "0".equals(job) && level >= 10;
    }

    /**
     * Drops whatever it was doing when it died.
     *
     * The plan that killed it is not worth resuming: an agent revived in Sleepywood with a
     * sixth of its health and walked straight back down the tunnel it had died in, because
     * that was still the way to where it had been going - twelve times in ten minutes.
     */
    private void rethinkAfterDying(Map<String, Integer> deaths) {
        int total = deaths.values().stream().mapToInt(Integer::intValue).sum();
        if (deathsRemembered >= 0 && total > deathsRemembered) {
            lastDiedAt = decisionsMade;
            destination = null;
            destinationFromModel = false;
            doorInMind = null;
            committedPortal = null;
            arrived();
        }
        deathsRemembered = total;
    }

    /**
     * Whether it is long enough since it last died to try going through a place that killed
     * it. Walled in at Sleepywood, Agent2 went through the dungeon that kills it four times in
     * a quarter of an hour; with a pause, whatever else there is to do comes first.
     */
    private boolean recoveredFromDying() {
        return decisionsMade - lastDiedAt >= RECOVER_FROM_DYING;
    }

    private int lastDiedAt = Integer.MIN_VALUE / 2;

    /** About fifteen minutes of decisions. */
    private static final int RECOVER_FROM_DYING = 1500;

    /** How many times the map it is in has killed it at about its level. */
    private int deathsHere;

    private static final double LEAVE_A_KILLING_GROUND = 1.5;

    /** Deaths that still count: within this many levels of where it is now. */
    private static final int DEATHS_COUNT_FOR = 5;

    /**
     * How many times each map has killed it at about the level it is now.
     *
     * Read from what it saw of its own deaths - "map:M killed_you_at_level 18" - so a map that
     * killed it as a level-8 beginner stops counting once it is level 13.
     */
    static Map<String, Integer> deathsNearLevelFor(Mind mind, int level) {
        return deathsNearLevel(mind, level);
    }

    private static Map<String, Integer> deathsNearLevel(Mind mind, int level) {
        Map<String, Integer> deaths = new HashMap<>();
        if (level <= 0) {
            return deaths;
        }
        for (Belief belief : mind.semantic().liveBeliefs()) {
            if (belief.predicate().equals("too_hard_at_level")) {
                // As good as dying there twice: a Magician at 25 spent more than half of half
                // an hour in Swampy Land catching its breath, and killed one thing.
                try {
                    if (level - Integer.parseInt(belief.object()) < DEATHS_COUNT_FOR) {
                        deaths.merge(belief.subject(), Places.KILLING_GROUND, Integer::sum);
                    }
                } catch (NumberFormatException ignored) {
                    // not a level
                }
                continue;
            }
            if (!belief.predicate().equals("killed_you_at_level")) {
                continue;
            }
            try {
                int at = Integer.parseInt(belief.object());
                if (level - at < DEATHS_COUNT_FOR) {
                    // An inherited death is one death, however many minds agreed on it when they
                    // were condensed. Counted by its support, one level-1 death on the road out of
                    // the tutorial counted as four, walled it off, and a generation bounced between
                    // a field and a side street eleven hundred times until it outgrew the number.
                    int died = belief.provenance() == Belief.Provenance.HEARSAY ? 1 : belief.supportedBy().size();
                    deaths.merge(belief.subject(), died, Integer::sum);
                }
            } catch (NumberFormatException ignored) {
                // not a level
            }
        }
        return deaths;
    }

    /**
     * The level people were seen hunting each map at, from recordings of them playing: where
     * several sessions disagree, the average, weighted by how often each was seen.
     */
    private static Map<String, Integer> huntedAt(Mind mind) {
        Map<String, double[]> sums = new HashMap<>();
        for (Belief belief : mind.semantic().liveBeliefs()) {
            if (!belief.predicate().equals("hunted_at_level")) {
                continue;
            }
            try {
                int at = Integer.parseInt(belief.object());
                int seen = belief.supportedBy().size();
                double[] sum = sums.computeIfAbsent(belief.subject(), map -> new double[2]);
                sum[0] += at * seen;
                sum[1] += seen;
            } catch (NumberFormatException ignored) {
                // not a level
            }
        }
        Map<String, Integer> levels = new HashMap<>();
        sums.forEach((map, sum) -> levels.put(map, (int) Math.round(sum[0] / sum[1])));
        return levels;
    }

    private static int levelOf(Mind mind) {
        for (Belief belief : mind.semantic().liveBeliefs()) {
            if (belief.subject().equals("self") && belief.predicate().equals("level")) {
                try {
                    return Integer.parseInt(belief.object());
                } catch (NumberFormatException ignored) {
                    return 0;
                }
            }
        }
        return 0;
    }

    /** Below this share of health with nothing to drink, it stops picking fights. */
    static final double HURT = 0.35;

    /** Below this it backs off even with something to drink, and lets the drinking catch up. */
    static final double BADLY_HURT = 0.2;

    /**
     * Stops fighting and backs away when hurt with nothing to heal with.
     *
     * Six deaths in two hours, all of them the same way: an agent at a fifth of its health,
     * carrying nothing to drink, walking up to the next monster because fighting was the
     * best-scoring thing in sight. Health comes back on its own to a character left alone,
     * so the thing to do is to be left alone: away from whatever is nearest, or, with nothing
     * near, standing still.
     */
    private void backOffWhenHurt(List<Choice> choices, WorldModel world, Point self) {
        if (world.hp() < 0 || world.maxHp() <= 0) {
            return;
        }
        double health = (double) world.hp() / world.maxHp();
        boolean nothingToDrink = world.inventory().known() && world.inventory().carried(agents.percept.Item.USE)
                .stream().noneMatch(item -> Survival.isDrinkable(item.itemId()));
        // Setting off hurt is walking into the next map's monsters hurt. Rest first - unless
        // this map is the one that keeps killing it, in which case leaving is the rest.
        boolean readyToTravel = health >= (nothingToDrink ? TRAVEL_UNAIDED : TRAVEL_WITH_POTIONS);
        if (!readyToTravel && deathsHere < Places.KILLING_GROUND) {
            choices.removeIf(choice -> choice.kind().equals("door"));
        }
        if (!(health < BADLY_HURT || (health < HURT && nothingToDrink))) {
            if (!readyToTravel && choices.stream().noneMatch(c -> !c.kind().equals("wander"))) {
                choices.add(new Choice("recover", new Intent.Wait(), "rest before setting off", RECOVER, null));
            }
            return;
        }
        choices.removeIf(choice -> choice.kind().equals("fight") || choice.kind().equals("loot"));
        Optional<WorldModel.Entity> threat = world.nearestMonster()
                .filter(monster -> monster.position().distance(self) < THREAT_RANGE);
        if (threat.isPresent()) {
            int away = self.x >= threat.get().position().x ? 1 : -1;
            choices.add(new Choice("recover",
                    new Intent.MoveTo(new Point(self.x + away * THREAT_RANGE, self.y)),
                    "back away from what is hurting me", RECOVER, null));
        } else {
            choices.add(new Choice("recover", new Intent.Wait(), "catch my breath", RECOVER, null));
        }
    }

    /** How healthy to be before taking a door: with nothing to drink, and with something. */
    static final double TRAVEL_UNAIDED = 0.7;
    static final double TRAVEL_WITH_POTIONS = 0.4;

    private static final int THREAT_RANGE = 300;
    private static final double RECOVER = 2.5;

    /** How many times this agent has walked into each map, counting every arrival. */
    private static Map<String, Integer> visitsTo(Mind mind) {
        Map<String, Integer> visits = new HashMap<>();
        for (Belief belief : mind.semantic().all()) {
            if (belief.subject().equals("self") && belief.predicate().equals("in_map")) {
                visits.merge(belief.object(), 1, Integer::sum);
            }
        }
        return visits;
    }

    /**
     * The places worth going, best first, for something slower and wider-eyed to choose from.
     *
     * The same list the reflexes pick from, so whatever the model is offered is somewhere the
     * agent knows the way to.
     */
    public List<Places.Place> placesWorthGoing(Mind mind, WorldModel world, int limit) {
        KnownWorld known = knownWorld(mind)
                .standingAt(KnownWorld.mapRef(world.mapId()), standingAt != null ? standingAt : world.selfPosition());
        String here = KnownWorld.mapRef(world.mapId());
        return places(known, here, mind).stream()
                .filter(place -> world.portals().stream()
                        .anyMatch(portal -> portal.name().equals(place.firstDoor())))
                .limit(limit)
                .toList();
    }

    /**
     * Sets off for a map the model chose, and holds to it until it arrives.
     *
     * The door in mind is dropped so the next decision picks the first door of this journey
     * rather than finishing a walk to a door that led somewhere else.
     */
    public void headFor(String map, String why) {
        if (jobAdvancementPending() && !map.equals(errandMap) && !map.equals(sentMap)) {
            return;         // somewhere else can wait until it has its calling
        }
        if (shortOfStats && !jobAdvancementPending()) {
            return;         // levelling: where to hunt is the reflexes' to weigh, not a tour
        }
        setOffFor(map, why, true);
        doorInMind = null;
        committedPortal = null;
    }

    /** Where the agent is heading, if anywhere. */
    public Optional<String> destination() {
        return Optional.ofNullable(destination);
    }

    /**
     * Onward rather than back. Among equally good doors, the one furthest from where the
     * agent walked in is the one that keeps it going in the direction it was already
     * heading - which is all "explore outward" can honestly mean to something that has never
     * seen a map of the world. It is a tie-break and nothing more: it misreads a map entered
     * from the middle, and now that routing exists it is no longer carrying the whole weight
     * of the agent's sense of direction.
     */
    private WorldModel.PortalTarget onwardOf(List<WorldModel.PortalTarget> doors) {
        if (arrivedAt != null && doors.size() > 1) {
            return doors.stream()
                    .max(Comparator.comparingDouble(door -> door.position().distance(arrivedAt)))
                    .orElseThrow();
        }
        return doors.get(random.nextInt(doors.size()));
    }

    /**
     * Every map this agent has ever stood in, from its own memory.
     *
     * Invalidated beliefs count: "I was in map 40000" stops being true when it leaves and
     * stays true as a thing that happened, which is exactly the distinction beliefs keep by
     * never being deleted.
     */
    private static Set<String> mapsVisited(Mind mind) {
        Set<String> maps = new HashSet<>();
        for (Belief belief : mind.semantic().all()) {
            if (belief.subject().equals("self") && belief.predicate().equals("in_map")) {
                maps.add(belief.object());
            }
        }
        return maps;
    }

    /**
     * Where other players were last said to be, excluding wherever this agent already is.
     *
     * Entirely hearsay: it comes from another agent announcing its own position in map chat
     * or a whisper. Nothing in the process is shared, so two agents on different machines
     * would find each other exactly the same way, or fail to in exactly the same way.
     */
    private static Set<String> companionMaps(Mind mind, int mapId, String selfRef) {
        String here = "map:" + mapId;
        Set<String> maps = new HashSet<>();
        for (Belief belief : mind.semantic().liveBeliefs()) {
            // Skipping our own player id as well as our own map, because a mind saved before
            // agents stopped overhearing themselves still holds one of these, and it can never
            // be corrected now that such claims are refused - it would simply sit there
            // forever, sending the agent back to a map it left to look for itself.
            if (belief.subject().startsWith("player:") && !belief.subject().equals(selfRef)
                    && belief.predicate().equals("in_map")
                    && !belief.object().equals(here)) {
                maps.add(belief.object());
            }
        }
        return maps;
    }

    /**
     * Looks through what NPCs have asked for and works out whether any of it is now payable.
     *
     * Re-read every decision rather than cached, because the two things that change the
     * answer - the agent's level and its purse - change without warning, and the whole point
     * is to notice the moment a condition that was out of reach stops being so.
     *
     * An NPC spoken to recently is skipped even when its price is met. Without that the
     * agent walks back the instant it is told something, is told the same thing again, and
     * walks back again; {@link #WORTH_ANOTHER_ASK} already encodes how long "recently"
     * should be for exactly this reason.
     */
    private void takeStockOfWhatIsOwed(Mind mind, WorldModel world, long tick) {
        errandMap = null;
        errandNpc = -1;
        int mesos = mesosHeld(mind);
        Set<String> stranders = strandedBy(mind);
        Set<String> silent = doesNotAnswer(mind);
        String here = KnownWorld.mapRef(world.mapId());
        Map<String, KnownWorld.Hop> reachable = null;
        int bestRank = -1;
        int bestHops = Integer.MAX_VALUE;
        cutOffFrom.clear();
        errandForACalling = false;
        for (Belief belief : mind.semantic().liveBeliefs()) {
            if (!belief.predicate().equals("wants_first")
                    || !belief.subject().startsWith("npc:")) {
                continue;
            }
            if (!canPay(belief.object(), world.level(), mesos, id -> world.inventory().count(id))
                    || !hasTheStats(belief.object(), world::stat)) {
                continue;
            }
            if (stranders.contains(belief.subject())) {
                continue;       // it will not accept anything from them, so there is no errand
            }
            // With a job, a price is an errand only if the NPC named it, and only while they
            // answer. Rich enough to pay any price it had heard of, Agent3 - a Cleric due its
            // third job - held prices other agents had whispered about Lith Harbor's cabs, shops
            // and ferrymen as its errand, and went back there two hundred times in a day, to be
            // met by people who do not answer. A beginner is let be: statues' callings come that way.
            if (world.job() != 0 && (silent.contains(belief.subject()) || !namedByThemselves(mind, belief))) {
                continue;
            }
            int npcId = npcIdIn(belief.subject());
            Integer spokenAt = greetedAt.get(npcId);
            if (npcId < 0 || (spokenAt != null && decisionsMade - spokenAt < WORTH_ANOTHER_ASK)) {
                continue;
            }
            Optional<String> whereItWas = lastSeenIn(mind, belief.subject());
            if (whereItWas.isEmpty()) {
                continue;       // heard the condition, never saw where; nothing to walk to
            }
            if (!whereItWas.get().equals(here)) {
                // Somewhere it cannot get back to is not an errand, and holding it hides the
                // ones it could run: Shanks's fare home, payable for ever once Agent0 was rich
                // and on Victoria, took the one errand slot from the four job statues whose
                // conditions it met, and it reached level seventeen without a job.
                if (reachable == null) {
                    reachable = knownWorld(mind).reachableFrom(here, Set.of());
                }
                if (!reachable.containsKey(whereItWas.get())) {
                    if (world.job() == 0 && STAT_ASKED.matcher(belief.object()).find()) {
                        cutOffFrom.add(whereItWas.get());   // a calling it cannot walk to
                    }
                    continue;
                }
            }
            int rank = errandRank(mind, world, belief);
            // A price to be taken somewhere is no errand of its own: rides are for when a way
            // needs them. The Sleepywood Hotel's "499 mesos" for its sauna, payable many times
            // over, had a Warrior pay, go in, walk out and pay again for half an hour.
            if (rank < CALLING_ERRAND && !ridesKnownFor(mind, belief.subject()).isEmpty()) {
                continue;
            }
            // Equal to the one it holds, the one standing here is the better: the Thief's
            // statue sent Agent2 to the Dark Lord's room, and with the two of them ranked the
            // same it walked straight out again, back towards the statue.
            int hops = whereItWas.get().equals(here) ? 0
                    : reachable == null || !reachable.containsKey(whereItWas.get()) ? Integer.MAX_VALUE
                    : reachable.get(whereItWas.get()).hops();
            boolean nearerTie = rank == bestRank && hops < bestHops;
            if (rank < 0 || (rank <= bestRank && !nearerTie)) {
                continue;       // not one to run, or no better than the one it holds
            }
            bestRank = rank;
            bestHops = hops;
            errandForACalling = rank >= CALLING_ERRAND && world.job() == 0;
            errandNpc = npcId;
            errandMap = whereItWas.get().equals(here) ? null : whereItWas.get();
            if (rank == BEST_ERRAND || world.job() != 0) {
                // One errand at a time; a plan you keep changing is not one. But a beginner
                // holds out for whoever offers a calling that suits it: the first payable
                // errands Agent0 and Agent2 found were a taxi fare and a hotel bill, and the
                // first statue Agent0 qualified for was the Pirate's.
                break;
            }
        }
        // Whoever stands where a statue offering a calling that suits it sends people, and has
        // not been heard yet, is who gives that calling. Agent1 rode the Warrior's statue to the
        // Warriors' Sanctuary and saw Dances with Balrog there, but he had named no condition,
        // so was no errand, and the fighter went back to Perion to hand in quests.
        // Ahead of the statue itself, whose part is only to send people there.
        if (world.job() == 0) {
            int instructorHops = Integer.MAX_VALUE;
            Set<String> heard = spokenTo(mind);
            // Nor somebody who never says a word, who can never be heard and so never stops
            // being the one who might give the calling. The Thief's statue sends people to
            // Kerning City, where Alex stands; the server has no script for him, and Agent2
            // greeted him five hundred and sixty times in an hour as its errand, at level 8.
            // Not before the calling can be taken, though: a generation born knowing every
            // instructor by hearsay has heard none of them itself, and at level 1 all four agents
            // set off for the instructors' rooms, two thirds of every decision spent walking and
            // not one level between them in ten minutes.
            for (Map.Entry<String, String> given : whereCallingsAreGiven(mind).entrySet()) {
                String instructorsRoom = given.getKey();
                if (world.level() < firstJobLevel(given.getValue())) {
                    continue;
                }
                for (Belief there : mind.semantic().liveBeliefs()) {
                    if (!there.predicate().equals("present_in") || !there.object().equals(instructorsRoom)
                            || !there.subject().startsWith("npc:") || heard.contains(there.subject())
                            || silent.contains(there.subject())) {
                        continue;
                    }
                    if (reachable == null) {
                        reachable = knownWorld(mind).reachableFrom(here, Set.of());
                    }
                    int hops = instructorsRoom.equals(here) ? 0
                            : reachable.containsKey(instructorsRoom) ? reachable.get(instructorsRoom).hops() : -1;
                    if (hops < 0 || hops >= instructorHops || stranders.contains(there.subject())) {
                        continue;
                    }
                    instructorHops = hops;
                    bestRank = BEST_ERRAND;
                    bestHops = hops;
                    errandForACalling = true;
                    errandNpc = npcIdIn(there.subject());
                    errandMap = instructorsRoom.equals(here) ? null : instructorsRoom;
                }
            }
        }
        // A quest under way, whose finisher is somewhere it can walk to, comes before any
        // price that is not a calling. Nothing took an agent to anybody it owed except
        // stumbling on them: Roger in Snail Garden and Sen in his house in Mushroom Town were
        // never gone back to, and every agent stood at the ferry with both quests open.
        // But not before a calling: a beginner's errand to anybody who named a calling's stats
        // stands. Agent1, a level-18 fighter with STR 89, gave its errands to medal quests
        // whose NPC only ever says the ranking is unavailable, and went on a world tour
        // instead of to the Warrior's statue.
        if (bestRank < CALLING_ERRAND) {
            Optional<String[]> owed = questToHandIn(mind, world, here);
            if (owed.isPresent()) {
                errandNpc = Integer.parseInt(owed.get()[0]);
                errandMap = owed.get()[1].equals(here) ? null : owed.get()[1];
            }
        }
        // Being sent somewhere, or having grown enough to go back to its trainer, comes before
        // anything somebody merely named a price for. It used to be asked only when no price
        // was payable - and with money, one always is: a level-35 Bowman with 394,000 mesos
        // held the Lith Harbor taxi's fare as its errand for good, and never went back to
        // Athena Pierce for its second job.
        int payableNpc = errandNpc;
        String payableMap = errandMap;
        errandNpc = -1;
        whereItWasSent(mind, world, here, tick);
        if (errandForACalling && payableNpc >= 0) {
            // Except an errand about its calling, which nothing it was told outranks: the Perion
            // cab's "I'll take you to Lith Harbor" was written down as being sent there, and
            // took a fighter away from the Warrior instructor it had come for.
            sentMap = null;
            sentWhy = null;
            errandNpc = payableNpc;
            errandMap = payableMap;
        } else if (sentMap != null || errandNpc >= 0) {
            errandMap = null;
        } else if (sentByTrainer && !cutOffFrom.isEmpty()) {
            // Sent across a sea for its job, the ride over is the errand, not a price somebody
            // here named: Agent2, sent from El Nath to the Dark Lord, kept a fare it could pay
            // to somebody in town as its errand, and the ride was never asked for.
            errandMap = null;
        } else {
            errandNpc = payableNpc;
        }
        if (errandNpc < 0 && sentMap == null && !cutOffFrom.isEmpty()) {
            askForARideBack(mind, here);
        }
        scrollForARide = sentByTrainer && !cutOffFrom.isEmpty() && rideWanted < 0
                && townOutOfReach(mind, world.mapId());
        boolean wasWalkingOut = walkingOut;
        walkingOut = sentByTrainer && !cutOffFrom.isEmpty() && rideWanted < 0
                && !(readAReturnScroll() && world.inventory().count(Shopkeeping.RETURN_SCROLL) > 0);
        if (walkingOut != wasWalkingOut) {
            doorInMind = null;      // chosen for some other reason
        }
        if (!walkingOut) {
            retriedWhileCutOff.clear();
        }
        if (KnownWorld.isOffLimits(here)) {
            leaveOffLimits(mind, world, here);
        }
        handInTheTest(mind, world);
        // Where the model wanted to go waits too: Agent3, with the INT for Magician, was
        // taking a taxi to Kerning City because that was the model's pick.
        if (jobAdvancementPending() && destinationFromModel) {
            destination = null;
            destinationFromModel = false;
        }
    }

    /**
     * Whether what it is doing is going for its calling: a beginner's errand to somebody who
     * offers one, a ride back towards one, or going back to its trainer having grown. While it
     * is, nothing a model suggests takes it anywhere else.
     */
    public boolean jobAdvancementPending() {
        return (errandForACalling && errandNpc >= 0)
                || (rideWanted >= 0 && !cutOffFrom.isEmpty())
                || TRAINER_WHY.equals(sentWhy)
                || sentByTrainer;
    }

    /** Whether where it is sent is where its trainer sent it. */
    private boolean sentByTrainer;

    /** Whether a quest under way was given by this NPC or is finished by them. */
    private static boolean questBusinessWith(Mind mind, String npcRef) {
        int npc = npcIdIn(npcRef);
        if (npc < 0) {
            return false;
        }
        Set<Integer> started = startedQuests(mind);
        return QuestBoard.offeredBy(npc).stream().anyMatch(started::contains)
                || QuestBoard.endedBy(npc).stream().anyMatch(started::contains);
    }

    /** Who trained it, as a ref, or null. */
    private static String trainerOf(Mind mind) {
        String trainer = null;
        for (Belief belief : mind.semantic().liveBeliefs()) {
            if (belief.subject().equals("self") && belief.predicate().equals("trained_by")) {
                trainer = belief.object();
            }
        }
        return trainer;
    }

    private static final String TRAINER_WHY = "the one who trained you, and you have grown since";

    /** Ticks before a trainer is worth going back to with nothing new, while the next job is due. */
    private static final long TRAINER_AGAIN = 3000;

    /** The tick of the decision being made. */
    private long nowTick;

    private long now() {
        return nowTick;
    }

    /** Where a calling it wants is, when it cannot walk there from here. */
    private final Set<String> cutOffFrom = new HashSet<>();

    /** The NPC whose ride it has decided to take, or -1. */
    private int rideWanted = -1;

    @Override
    public int rideWanted() {
        return rideWanted;
    }

    @Override
    public String rideTo() {
        return rideTo;
    }

    private String rideTo;

    /** When it last went to ask each NPC for a ride, so one that will not take it is not pestered. */
    private final Map<Integer, Integer> rideAskedAt = new HashMap<>();
    private static final int ASK_FOR_A_RIDE_AGAIN = 300;

    /**
     * Cut off on foot from something it wants, goes to ask somebody for a ride back.
     *
     * Who: somebody it can walk to here who has also been seen somewhere else - somewhere the
     * thing it wants can be walked to from. That is what a travel agent looks like from the
     * outside, and nothing else told Agent1 that Spinel, who took it to Zipangu, stands at the
     * Mushroom Shrine to take people back; it hunted far above itself in the forests there
     * and died, with the Warrior's statue an island away.
     */
    private void askForARideBack(Mind mind, String here) {
        KnownWorld known = knownWorld(mind);
        Set<String> onFoot = known.reachableFrom(here, Set.of()).keySet();
        Set<String> stranders = strandedBy(mind);
        Map<String, Integer> doorsOnFrom = new HashMap<>();
        int bestNpc = -1;
        String bestNear = null;
        int bestDoors = Integer.MAX_VALUE;
        for (String npc : peopleKnownOf(mind)) {
            int npcId = npcIdIn(npc);
            if (npcId < 0 || stranders.contains(npc)
                    || decisionsMade - rideAskedAt.getOrDefault(npcId, -ASK_FOR_A_RIDE_AGAIN) < ASK_FOR_A_RIDE_AGAIN) {
                continue;
            }
            Set<String> standsIn = known.whereStands(npc);
            Optional<String> near = standsIn.stream().filter(m -> m.equals(here) || onFoot.contains(m)).findFirst();
            if (near.isEmpty()) {
                continue;
            }
            // Where they are known to take people decides it; only somebody whose rides are
            // unknown is judged by where else they stand. And the nearer the ride lands to
            // what it wants, the better: Rooney stands in every town too, and his ride is to
            // Happyville, from which the way on is another ride again.
            Set<String> ridesTo = ridesKnownFor(mind, npc);
            Set<String> landings = ridesTo.isEmpty() ? standsIn : ridesTo;
            for (String landing : landings) {
                if (landing.equals(here) || onFoot.contains(landing)) {
                    continue;
                }
                int doors = doorsOnFrom.computeIfAbsent(landing, f -> {
                    Map<String, KnownWorld.Hop> fromThere = known.reachableFrom(f, Set.of());
                    int fewest = Integer.MAX_VALUE;
                    for (String target : cutOffFrom) {
                        int hops = target.equals(f) ? 0
                                : fromThere.containsKey(target) ? fromThere.get(target).hops() : Integer.MAX_VALUE;
                        fewest = Math.min(fewest, hops);
                    }
                    return fewest;
                });
                if (doors < bestDoors) {
                    bestDoors = doors;
                    bestNpc = npcId;
                    bestNear = near.get();
                }
            }
        }
        if (bestNpc < 0) {
            return;
        }
        errandNpc = bestNpc;
        errandMap = bestNear.equals(here) ? null : bestNear;
        rideWanted = bestNpc;
        rideTo = null;          // wherever they go back to will do
    }

    /** Where somebody offering a calling that suits it takes people. */
    private Map<String, String> whereCallingsAreGiven(Mind mind) {
        Map<String, String> guides = new HashMap<>();
        for (Belief belief : mind.semantic().liveBeliefs()) {
            if (belief.predicate().equals("offers_calling")
                    && disposition.callingsThatSuit().contains(belief.object())) {
                guides.put(belief.subject(), belief.object());
            }
        }
        Map<String, String> rooms = new HashMap<>();
        for (Belief belief : mind.semantic().liveBeliefs()) {
            if (guides.containsKey(belief.subject())
                    && (belief.predicate().equals("takes_you_to") || belief.predicate().equals("sends_you_to"))
                    && belief.object().startsWith("map:")) {
                rooms.putIfAbsent(belief.object(), guides.get(belief.subject()));
            }
        }
        return rooms;
    }

    /** The level a beginner can take a calling at: eight for a Magician, ten for the rest. */
    static int firstJobLevel(String calling) {
        return "magician".equalsIgnoreCase(calling) ? 8 : 10;
    }

    /**
     * What it knows of the world, less rides it cannot count on: one asked for lately that came
     * to nothing, and - with a job - a statue's, which only beginners are given. A Thief due its
     * second job routed from Lith Harbor through the Thief's statue's warp to the hideout, was
     * not given it, and with no door to walk the way it meant went to and fro on last resorts.
     */
    private KnownWorld knownWorld(Mind mind) {
        Set<String> refused = new HashSet<>();
        rideAskedAt.forEach((npc, at) -> {
            if (decisionsMade - at < ASK_FOR_A_RIDE_AGAIN) {
                refused.add("npc:" + npc);
            }
        });
        for (Belief belief : mind.semantic().liveBeliefs()) {
            if (jobKnown > 0
                    && (belief.predicate().equals("offers_calling") || belief.predicate().equals("sent_you_on"))) {
                refused.add(belief.subject());
            }
            if (belief.predicate().equals("gave_no_ride_at_level") && givenUpLately(belief.object())) {
                refused.add(belief.subject());
            }
        }
        return KnownWorld.rememberedBy(mind.semantic().liveBeliefs()).refusingRidesFrom(refused);
    }

    /**
     * Asked for a ride again without having gone anywhere since.
     *
     * The Thief's statue in Lith Harbor warps beginners to the hideout and tells a Bandit only
     * to keep training. Agent2 had written its warp down as a way to Kerning City, and with no
     * belief saying the statue offers a calling - it took its job before those were kept -
     * nothing struck the warp out for longer than the wait between asks. It asked, was told to
     * keep training, and asked again, for five hours. Three asks in one map with no ride is
     * written down, so it holds after a restart too, until the agent has grown a few levels.
     */
    private void askedForARide(Mind mind, int npcId) {
        if (ridesAskedHere.merge(npcId, 1, Integer::sum) >= RIDE_TRIES && levelKnown > 0) {
            mind.infer("npc:" + npcId, "gave_no_ride_at_level", String.valueOf(levelKnown), tickNow);
            ridesAskedHere.remove(npcId);
        }
    }

    private boolean givenUpLately(String level) {
        try {
            return levelKnown - Integer.parseInt(level) < GIVE_UP_FOR_LEVELS;
        } catch (NumberFormatException e) {
            return false;
        }
    }

    private final Map<Integer, Integer> ridesAskedHere = new HashMap<>();
    private final Map<Integer, Integer> rideWalks = new HashMap<>();
    static final int RIDE_TRIES = 3;
    private long tickNow;

    /** The job it last had, for choosing which rides it can count on. */
    private int jobKnown;
    private int levelKnown;
    private Map<Integer, String> questStates = Map.of();

    /** Whether a quest could be started now: whether a player would see its marker. */
    private boolean couldStart(int questId) {
        if (walledInBy.contains(questId)) {
            return false;
        }
        if (levelKnown <= 0 || jobKnown < 0) {
            return true;        // not yet told its level and job: nothing to rule out with
        }
        return QuestBoard.canStart(questId, levelKnown, jobKnown, questStates::get);
    }

    /**
     * Quests given up because they walled the agent in, a few levels ago or fewer. Taken up
     * again straight away, the milk quest's owner would send it back into the stable it had
     * just got out of.
     */
    private Set<Integer> walledInBy = Set.of();

    private Set<Integer> walledInBy(Mind mind) {
        Set<Integer> quests = new HashSet<>();
        for (Belief belief : mind.semantic().liveBeliefs()) {
            if (belief.predicate().equals("walled_you_in_at_level") && belief.subject().startsWith("quest:")
                    && givenUpLately(belief.object())) {
                try {
                    quests.add(Integer.parseInt(belief.subject().substring("quest:".length())));
                } catch (NumberFormatException notAQuest) {
                    // not ours
                }
            }
        }
        return quests;
    }

    static Map<Integer, String> questStatesIn(Mind mind) {
        Map<Integer, String> states = new HashMap<>();
        for (Belief belief : mind.semantic().liveBeliefs()) {
            if (belief.predicate().equals("state") && belief.subject().startsWith("quest:")) {
                try {
                    states.put(Integer.parseInt(belief.subject().substring(6)), belief.object());
                } catch (NumberFormatException notAQuest) {
                    // not ours
                }
            }
        }
        return states;
    }

    /**
     * Notices a map where most of the time goes on getting its breath back, and remembers it as
     * too hard at this level, so it is hunted elsewhere until the agent has grown.
     */
    private void noticeTooHard(Mind mind, WorldModel world, String kind, long tick) {
        if (world.mapId() != recoverMap) {
            recoverMap = world.mapId();
            recoverHere = 0;
            decidedHere = 0;
        }
        decidedHere++;
        if ("recover".equals(kind)) {
            recoverHere++;
        }
        if (decidedHere >= TOO_HARD_AFTER && recoverHere * 2 > decidedHere && world.level() > 0) {
            mind.infer(KnownWorld.mapRef(world.mapId()), "too_hard_at_level", String.valueOf(world.level()), tick);
            recoverHere = 0;
            decidedHere = 0;
        }
    }

    private int recoverMap = -1;
    private int recoverHere;
    private int decidedHere;
    private static final int TOO_HARD_AFTER = 200;

    /**
     * Keeps account of what it earns where, and writes it down every few minutes and whenever
     * it leaves or grows a level (see {@link Yields}). Earned is what the experience bar
     * gained, less what dying took back off it; the minutes are all of them, getting its
     * breath back and walking about included, because those are what a place costs.
     */
    private void measureYield(Mind mind, WorldModel world, long tick) {
        long now = clock.getAsLong();
        int map = world.mapId();
        int level = world.level();
        long newest = lastExpEpisode;
        for (agents.memory.Episode episode : mind.episodic().recent(YIELD_LOOKBACK)) {
            if (episode.id() > lastExpEpisode
                    && episode.observation() instanceof agents.percept.Observation.ExpGained gained) {
                earned += gained.amount();
            }
            newest = Math.max(newest, episode.id());
        }
        lastExpEpisode = newest;
        int bar = world.stat("EXP");
        if (bar >= 0 && lastBar >= 0 && level == yieldLevel && bar < lastBar) {
            earned -= lastBar - bar;
        }
        lastBar = bar;
        monstersWhileMeasuring |= world.monsterCount() > 0;
        if (map != crowdMap) {
            noteTheCrowd(mind, tick);
            crowdMap = map;
        }
        crowdSeen += world.monsterCount();
        crowdLooks++;
        boolean moved = map != yieldMap || level != yieldLevel;
        if (!moved && now - yieldSince < YIELD_PERIOD) {
            return;
        }
        // Stays add up, map by map, until there are enough minutes among monsters to say what
        // hunting there is worth. Measured one stay at a time, a new generation on Maple Island
        // never stood anywhere three minutes together and measured nothing at all. A town adds
        // nothing: only minutes spent among monsters count.
        if (yieldMap > 0 && yieldLevel > 0 && monstersWhileMeasuring) {
            double[] stays = staysAt.computeIfAbsent(yieldMap, m -> new double[2]);
            stays[0] += (now - yieldSince) / 60_000.0;
            stays[1] += earned;
            if (stays[0] >= YIELD_LEAST_MINUTES) {
                mind.saw(KnownWorld.mapRef(yieldMap), Yields.EARNS_PER_MINUTE,
                        Yields.measurement(yieldLevel, Math.max(0, stays[1]) / stays[0]), tick);
                staysAt.remove(yieldMap);
                ratesKnownAt = Integer.MIN_VALUE / 2;
            }
        }
        if (level != yieldLevel) {
            staysAt.clear();        // minutes at the last level say nothing about this one
        }
        if (moved) {
            ratesKnownAt = Integer.MIN_VALUE / 2;
        }
        yieldMap = map;
        yieldLevel = level;
        yieldSince = now;
        earned = 0;
        monstersWhileMeasuring = world.monsterCount() > 0;
    }

    /**
     * Writes down how crowded the map just left was, when it was there long enough to say, and
     * only where something lived: a town is not an empty hunting ground.
     */
    private void noteTheCrowd(Mind mind, long tick) {
        if (crowdMap > 0 && crowdLooks >= CROWD_LEAST_LOOKS && crowdSeen > 0) {
            mind.saw(KnownWorld.mapRef(crowdMap), Yields.CROWDED_WITH,
                    String.valueOf(Math.round((double) crowdSeen / crowdLooks)), tick);
        }
        crowdSeen = 0;
        crowdLooks = 0;
    }

    private int crowdMap = -1;
    private long crowdSeen;
    private int crowdLooks;
    /** Decisions in a map before how crowded it is says anything. */
    private static final int CROWD_LEAST_LOOKS = 60;

    /**
     * What it expects a minute anywhere and what it has measured, and whether somewhere it can
     * get to beats here by enough to leave for. Worked out again when a measurement is written,
     * on arriving somewhere and every few hundred decisions, not on every one: it reads every
     * belief, and what monsters give changes slowly.
     */
    private void knowRates(Mind mind, String here, int level, int bar) {
        if (decisionsMade - ratesKnownAt < RATES_KEPT_FOR && level == ratesLevel) {
            return;
        }
        ratesKnownAt = decisionsMade;
        ratesLevel = level;
        List<Belief> beliefs = mind.semantic().liveBeliefs();
        expectedRates = Yields.expected(beliefs, level);
        Map<String, Double> measured = Yields.measured(beliefs, level);
        Double measuredHere = measured.get(here);
        rateHere = measuredHere == null ? 0 : measuredHere;
        Set<String> reachable = KnownWorld.rememberedBy(beliefs).reachableFrom(here, killingGrounds).keySet();
        double bestOnFoot = expectedRates.entrySet().stream()
                .filter(e -> e.getKey().equals(here) || reachable.contains(e.getKey()))
                .mapToDouble(Map.Entry::getValue).max().orElse(0);
        double onFoot = Math.max(bestOnFoot, rateHere);
        // Somewhere it knows of pays far better, and it cannot walk there: what an agent born
        // knowing Orbis's monsters from a predecessor who went there should notice.
        boolean betterBeyondReach = expectedRates.entrySet().stream()
                .anyMatch(e -> !reachable.contains(e.getKey()) && !e.getKey().equals(here)
                        && !killingGrounds.contains(e.getKey()) && e.getValue() >= Math.max(onFoot, 1) * BETTER_BY);
        // Nowhere to hunt known within reach is somewhere unexplored, not a stall. Just off the
        // boat in Orbis, nobody had fought anything in Ossyria, so the best on foot was nothing
        // and every level an eternity: "stalled", the two agents were drawn back to whoever
        // offers passage - the boat back to Ellinia - and Orbis Park went unvisited.
        huntingKnownOnFoot = bestOnFoot > 0 || rateHere > 0;
        levellingStalled = !measured.isEmpty() && level >= STALLS_FROM_LEVEL && huntingKnownOnFoot
                && (hoursToLevel(level, bar, onFoot) > STALLED_HOURS || betterBeyondReach);
        betterGround = null;
        outgrownHere = false;
        if (measuredHere == null) {
            return;
        }
        double toBeat = Math.max(measuredHere, 1) * BETTER_BY;
        betterGround = expectedRates.entrySet().stream()
                .filter(e -> !e.getKey().equals(here) && reachable.contains(e.getKey()))
                .filter(e -> e.getValue() >= toBeat)
                .max(Map.Entry.comparingByValue())
                .map(Map.Entry::getKey).orElse(null);
        outgrownHere = betterGround != null;
    }

    /**
     * Hours to the next level at this rate, read off the experience bar the way a player reads
     * it: how far along it is, and how long the last few minutes took to fill it.
     */
    static double hoursToLevel(int level, int bar, double perMinute) {
        if (perMinute <= 0) {
            return Double.POSITIVE_INFINITY;
        }
        long left = Math.max(0, (long) constants.game.ExpTable.getExpNeededForLevel(level) - Math.max(0, bar));
        return left / perMinute / 60;
    }

    /**
     * Whether nothing it can walk to will see it to the next level in good time: levelling has
     * stalled on foot, and the way on is somebody's offer to take it somewhere else.
     */
    @Override
    public boolean levellingStalled() {
        return levellingStalled;
    }

    @Override
    public void inTransit(boolean riding) {
        this.riding = riding;
    }

    /** Being carried somewhere: a ride paid for and not yet arrived. */
    private boolean riding;

    /**
     * "Already travelling, please be patient for the next one" is not a ride refused. Counted
     * as one, three missed departures of a boat that leaves every quarter of an hour would
     * have struck it off until the next level.
     */
    @Override
    public void toldToWait(int npcId) {
        ridesAskedHere.remove(npcId);
        rideAskedAt.put(npcId, decisionsMade - ASK_FOR_A_RIDE_AGAIN + ASK_AGAIN_WHEN_TOLD_TO_WAIT);
    }

    private static final int ASK_AGAIN_WHEN_TOLD_TO_WAIT = 100;

    /** Where experience is measured, since when, and what has been earned there so far. */
    private int yieldMap = -1;
    private int yieldLevel = -1;
    private long yieldSince;
    private long earned;
    private int lastBar = -1;
    private long lastExpEpisode = -1;
    private boolean monstersWhileMeasuring;
    /** Minutes and experience from stays too short to write down yet, by map, at this level. */
    private final Map<Integer, double[]> staysAt = new HashMap<>();

    private Map<String, Double> expectedRates = Map.of();
    private double rateHere;
    /** Somewhere it can walk to that pays enough better than here to leave for, or null. */
    private String betterGround;
    private boolean outgrownHere;
    private boolean levellingStalled;
    /** Whether anywhere to hunt is known within reach - false on a continent never hunted on. */
    private boolean huntingKnownOnFoot = true;
    private int ratesKnownAt = Integer.MIN_VALUE / 2;
    private int ratesLevel = -1;

    /** Wall-clock time, in milliseconds; tests set their own. */
    private java.util.function.LongSupplier clock = System::currentTimeMillis;

    void clock(java.util.function.LongSupplier clock) {
        this.clock = clock;
    }

    /** Episodes looked back through for experience since the last decision. */
    private static final int YIELD_LOOKBACK = 256;

    /** How often a stay is written down, and the fewest minutes in a map worth writing. */
    private static final long YIELD_PERIOD = 5 * 60_000;
    private static final double YIELD_LEAST_MINUTES = 3;

    private static final int RATES_KEPT_FOR = 300;

    /** How many times what it earns here somewhere must promise before it is worth leaving for. */
    static final double BETTER_BY = 2;

    /** How much a better hunting ground in reach adds to the pull of a door. */
    static final double OUTGROWN_PULL = 1.0;

    /**
     * Hours to a level, at the best it can find on foot, past which levelling has stalled.
     * Four agents in their forties made between 45 and 310 experience a minute on Victoria
     * Island, a day or more a level; Ossyria, a boat ride away, is where people go next.
     * Two hours rather than a day: at a day nobody ever went, while agents in their thirties
     * levelled every hour or so on Victoria and would have kept to it into their fifties.
     */
    static final double STALLED_HOURS = 2;
    private static final int STALLS_FROM_LEVEL = 20;

    /** Where somebody is known to have taken people. */
    private static Set<String> ridesKnownFor(Mind mind, String npc) {
        Set<String> to = new HashSet<>();
        for (Belief belief : mind.semantic().liveBeliefs()) {
            if (belief.subject().equals(npc) && belief.predicate().equals("takes_you_to")) {
                to.add(belief.object());
            }
        }
        return to;
    }

    /**
     * Somewhere it is not to be: finding the way out is the errand, before anything else.
     * Somebody here known to take people somewhere else first; anybody here not yet asked
     * otherwise, since asking is the only way out of Happyville.
     */
    private void leaveOffLimits(Mind mind, WorldModel world, String here) {
        Optional<WorldModel.Entity> out = world.visibleNpcs().stream()
                .filter(npc -> ridesKnownFor(mind, "npc:" + npc.typeId()).stream()
                        .anyMatch(to -> !KnownWorld.isOffLimits(to)))
                .findFirst()
                .or(() -> world.visibleNpcs().stream()
                        .filter(npc -> decisionsMade - rideAskedAt.getOrDefault(npc.typeId(), -ASK_FOR_A_RIDE_AGAIN)
                                >= ASK_FOR_A_RIDE_AGAIN)
                        .findFirst());
        out.ifPresent(npc -> {
            errandNpc = npc.typeId();
            errandMap = null;
            sentMap = null;
            rideWanted = npc.typeId();
            rideTo = null;
            errandForACalling = true;       // leaving here comes before anything here
        });
    }

    /**
     * In a second-job test, once it holds what it was asked to collect, whoever is there is who
     * to give it to. A Warrior killed fifty-two monsters in the test for its second job, and
     * fifty-two Dark Marbles fell - and, on its way to its calling, it spoke to nobody but the
     * trainer it was sent by, so it never spoke to the colleague inside who takes them, and
     * fought on until its potions ran out and it died.
     */
    private void handInTheTest(Mind mind, WorldModel world) {
        int map = world.mapId();
        if (map < TEST_MAPS_FROM || map > TEST_MAPS_TO || world.visibleNpcs().isEmpty()) {
            return;
        }
        int mesos = mesosHeld(mind);
        // Only what a test asks for: the things it is collected in, 4031xxx, like the marbles.
        // Any request at all would do otherwise, and a Magician holding three of Roger's apples
        // took the test as done and greeted the one inside twenty-five thousand times.
        boolean holdsIt = mind.semantic().liveBeliefs().stream()
                .filter(b -> b.predicate().equals("wants_first") && TEST_ITEMS.matcher(b.object()).find())
                .anyMatch(b -> canPay(b.object(), world.level(), mesos, id -> world.inventory().count(id)))
                // Or asked to do something with so many of a thing, however it was read: the
                // Warrior's instructor's "collect 30 Dark Marbles" came back as "use x30".
                || mind.semantic().liveBeliefs().stream()
                        .filter(b -> b.predicate().equals("asked_you_to"))
                        .map(b -> ITEM_TIMES.matcher(b.object()))
                        .anyMatch(m -> m.find() && m.group(1).startsWith("4031")
                                && world.inventory().count(Integer.parseInt(m.group(1)))
                                        >= Integer.parseInt(m.group(2)));
        // Or nothing left to heal with and badly hurt: then the colleague is the way out, to
        // restock and try again, rather than backing away from the monsters until they win.
        boolean spent = world.hp() >= 0 && world.maxHp() > 0 && world.hp() < world.maxHp() * TEST_GIVE_UP
                && world.inventory().carried(agents.percept.Item.USE).stream()
                        .noneMatch(item -> Survival.isDrinkable(item.itemId())
                                && knownHealers(mind).contains("item:" + item.itemId()));
        if (!holdsIt && !spent) {
            return;
        }
        WorldModel.Entity colleague = world.visibleNpcs().get(0);
        errandNpc = colleague.typeId();
        errandMap = null;
        sentMap = null;
        errandForACalling = true;
    }

    private static final Pattern TEST_ITEMS = Pattern.compile("item:4031\\d{3}\\b");

    private static boolean inATest(WorldModel world) {
        return world.mapId() >= TEST_MAPS_FROM && world.mapId() <= TEST_MAPS_TO;
    }

    private static final Pattern ITEM_TIMES = Pattern.compile("item:(\\d+) x(\\d+)");
    private static final double TEST_GIVE_UP = 0.4;
    private static final int TEST_MAPS_FROM = 108000000;
    private static final int TEST_MAPS_TO = 108000999;

    /** Everyone it has seen or heard of standing anywhere. */
    private static Set<String> peopleKnownOf(Mind mind) {
        Set<String> people = new java.util.TreeSet<>();
        for (Belief belief : mind.semantic().liveBeliefs()) {
            if (belief.subject().startsWith("npc:")
                    && (belief.predicate().equals("present_in") || belief.predicate().equals("talks_in"))) {
                people.add(belief.subject());
            }
        }
        return people;
    }

    /**
     * When the way to where it is going starts with somebody's ride, goes to them and asks,
     * rather than looking for a door that is not the way.
     */
    private boolean rideOnTheWay(List<Choice> choices, WorldModel world, Mind mind, Point self) {
        if (destination == null) {
            return false;
        }
        // Not with whoever it came for standing here: the cab from Henesys brought two agents
        // to the job statues in Lith Harbor, and the next cab out outscored walking over.
        // (Here meaning neither an errand's map nor where it is sent is elsewhere: going back to
        // a trainer holds the trainer as the errand and the trainer's map as where it is sent,
        // and taking that for "here" kept a Thief due its second job from the Henesys cab.)
        if (errandNpc >= 0 && errandMap == null && sentMap == null) {
            return false;
        }
        String here = KnownWorld.mapRef(world.mapId());
        KnownWorld known = knownWorld(mind);
        KnownWorld.Hop hop = known.reachableFrom(here, Set.of()).get(destination);
        if (hop == null || !KnownWorld.isRide(hop.firstDoor())) {
            return false;
        }
        int npcId = npcIdIn(KnownWorld.rideNpc(hop.firstDoor()));
        if (decisionsMade - rideAskedAt.getOrDefault(npcId, -ASK_FOR_A_RIDE_AGAIN) < ASK_FOR_A_RIDE_AGAIN) {
            // Asked them lately and it came to nothing - or is coming to something, which the
            // conversation, answered as a ride, sees through without asking again. Letting the
            // ride wanted ask regardless had a fighter ask the Thief's statue for its ride, and
            // turn the Thief's calling down, every step for as long as it stood there.
            return false;
        }
        String landing = known.exitTo(here, hop.firstDoor()).orElse(null);
        // A ride with a price in hand first: the ticket, from whoever handed one over before.
        // Asked without it, Cherry only says "make sure you got a ticket", and three of those
        // strike her ride off until the next level.
        Optional<int[]> price = itemPrice(mind, "npc:" + npcId);
        if (price.isPresent() && world.inventory().count(price.get()[0]) < price.get()[1]) {
            return fetchThePrice(choices, world, mind, self, price.get()[0], npcId);
        }
        fetchingFrom = -1;
        Optional<WorldModel.Entity> npc = world.visibleNpcs().stream().filter(n -> n.typeId() == npcId).findFirst();
        if (npc.isEmpty()) {
            return false;
        }
        Point where = npc.get().position();
        double score = ERRAND + RIDE;
        boolean close = IntentExecutor.canSpeakTo(world.mapId(), self, where, NPC_RANGE);
        choices.add(new Choice("door",
                close ? new Intent.TalkTo(npc.get().objectId(), npcId, where) : new Intent.MoveTo(where),
                "ask for a ride towards " + destination, score,
                () -> {
                    rideWanted = npcId;
                    rideTo = landing;
                    if (close) {
                        rideAskedAt.put(npcId, decisionsMade);
                        greetedAt.put(npcId, decisionsMade);
                        askedForARide(mind, npcId);
                    } else if (rideWalks.merge(npcId, 1, Integer::sum) >= WALK_BACK_TRIES) {
                        // A walk to them that never arrives is an ask that came to nothing too:
                        // Agent2 set off for the Thief's statue five hundred times in twenty
                        // minutes, turned back for the medal NPC each time, and never got there
                        // to be told no.
                        rideWalks.remove(npcId);
                        rideAskedAt.put(npcId, decisionsMade);
                        askedForARide(mind, npcId);
                    }
                }));
        return true;
    }

    /** What taking a ride on the way is worth, over an errand. */
    private static final double RIDE = 1.0;

    /**
     * The item, and how many, somebody said or showed they want first - "1 item:4031045".
     *
     * Only a ticket-like thing: something from the etc pocket. A generation inherited "Shanks
     * wants 150 item:2000000" - his 150 mesos read as 150 red potions - went to fetch the
     * potions from nobody, never asked him for the ferry, and walked Maple Island's roads
     * between Split Road and Southperry for an hour.
     */
    static Optional<int[]> itemPrice(Mind mind, String npcRef) {
        for (Belief belief : mind.semantic().liveBeliefs()) {
            if (belief.subject().equals(npcRef) && belief.predicate().equals("wants_first")) {
                Matcher item = ITEM_PRICE.matcher(belief.object());
                if (item.matches() && Integer.parseInt(item.group(2)) / 1_000_000 == ETC) {
                    return Optional.of(new int[] {Integer.parseInt(item.group(2)), Integer.parseInt(item.group(1))});
                }
            }
        }
        // Or the ticket a boat everybody knows of takes.
        return Crossings.rideBy(npcIdIn(npcRef)).filter(ride -> ride.ticket() > 0)
                .map(ride -> new int[] {ride.ticket(), 1});
    }

    private static final int ETC = 4;

    private static final Pattern ITEM_PRICE = Pattern.compile("(\\d+) item:(\\d+)");

    /**
     * Goes to whoever handed over what a ride costs, if they stand here, and asks again. The
     * ticket seller at Ellinia Station asks "are you sure you want to purchase?", and the
     * conversation is told to say yes to the one it came to for the fare.
     */
    private boolean fetchThePrice(List<Choice> choices, WorldModel world, Mind mind, Point self, int itemId, int rideNpc) {
        Set<Integer> givers = new HashSet<>();
        for (Belief belief : mind.semantic().liveBeliefs()) {
            if (belief.subject().equals("item:" + itemId) && belief.predicate().equals("given_by")) {
                givers.add(npcIdIn(belief.object()));
            }
        }
        givers.addAll(sellersOf(mind, itemId, rideNpc));
        givers.remove(rideNpc);
        Optional<WorldModel.Entity> giver = world.visibleNpcs().stream()
                .filter(n -> givers.contains(n.typeId())).findFirst();
        if (giver.isEmpty()) {
            // Nobody here to get it from: as good as asking and being told no, so a ride it
            // cannot pay for is struck off like any other that never comes, not headed for
            // forever.
            fetchingFrom = -1;
            rideAskedAt.put(rideNpc, decisionsMade);
            askedForARide(mind, rideNpc);
            return false;
        }
        int giverId = giver.get().typeId();
        if (decisionsMade - greetedAt.getOrDefault(giverId, -ASK_FOR_THE_PRICE_AGAIN) < ASK_FOR_THE_PRICE_AGAIN) {
            return false;
        }
        Point where = giver.get().position();
        boolean close = IntentExecutor.canSpeakTo(world.mapId(), self, where, NPC_RANGE);
        choices.add(new Choice("door",
                close ? new Intent.TalkTo(giver.get().objectId(), giverId, where) : new Intent.MoveTo(where),
                "get what the ride costs from npc:" + giverId, ERRAND + RIDE,
                () -> {
                    fetchingFrom = giverId;
                    fetchingFor = rideNpc;
                    if (close) {
                        greetedAt.put(giverId, decisionsMade);
                    }
                }));
        return true;
    }

    private static final int ASK_FOR_THE_PRICE_AGAIN = 50;

    /** Whoever it has gone to for the price of a ride, or -1. */
    private int fetchingFrom = -1;

    @Override
    public int fetchingFrom() {
        return fetchingFrom;
    }

    /** The ride the ticket being bought is for, or -1. */
    private int fetchingFor = -1;

    @Override
    public int fetchingFor() {
        return fetchingFor;
    }

    /**
     * Where the ticket for a ride further on is sold, when that is somewhere else on the way:
     * gone to first, and no ride asked for until it is bought.
     */
    private String fareMap;

    /**
     * A ticket for a ride on the way, bought before setting off for the ride, from wherever it
     * is sold. Orbis's ticket booth is in the station hall, and Rini, who takes the ticket for
     * Ellinia, on a platform past the usher; the price was looked for only beside her, and with
     * nobody there to sell it her ride was struck off.
     *
     * @return whether buying it here is what to do now; otherwise {@link #fareMap} says where
     *         to go for it, if anywhere
     */
    private boolean fareOnTheWay(List<Choice> choices, WorldModel world, Mind mind, Point self) {
        String wasFareMap = fareMap;
        fareMap = null;
        try {
            if (destination == null) {
                return false;
            }
            String here = KnownWorld.mapRef(world.mapId());
            KnownWorld known = knownWorld(mind);
            Map<String, KnownWorld.Hop> reach = known.reachableFrom(here, Set.of());
            KnownWorld.Hop whole = reach.get(destination);
            if (whole == null) {
                return false;
            }
            for (int[] ride : ridesWithAPrice(mind)) {
                Optional<int[]> price = itemPrice(mind, "npc:" + ride[0]);
                if (price.isEmpty() || world.inventory().count(price.get()[0]) >= price.get()[1]) {
                    continue;
                }
                KnownWorld.Hop toRide = reach.get(KnownWorld.mapRef(ride[1]));
                String landing = KnownWorld.mapRef(ride[2]);
                KnownWorld.Hop after = landing.equals(destination) ? new KnownWorld.Hop(0, null)
                        : known.reachableFrom(landing, Set.of()).get(destination);
                if (toRide == null || after == null || toRide.hops() + 1 + after.hops() > whole.hops()) {
                    continue;       // not on the way
                }
                Set<Integer> sellers = sellersOf(mind, price.get()[0], ride[0]);
                if (world.visibleNpcs().stream().anyMatch(npc -> sellers.contains(npc.typeId()))) {
                    return fetchThePrice(choices, world, mind, self, price.get()[0], ride[0]);
                }
                for (int seller : sellers) {
                    Optional<String> sold = whereSold(mind, seller);
                    if (sold.isPresent() && !sold.get().equals(here) && reach.containsKey(sold.get())) {
                        fareMap = sold.get();
                        return false;
                    }
                }
            }
            return false;
        } finally {
            if (!java.util.Objects.equals(fareMap, wasFareMap)) {
                doorInMind = null;      // chosen for the way, not the ticket - or the other way round
            }
        }
    }

    /** Rides it knows of that take a ticket, as {npc, from map, to map}. */
    private static List<int[]> ridesWithAPrice(Mind mind) {
        List<int[]> rides = new ArrayList<>();
        for (Crossings.Ride ride : Crossings.RIDES) {
            if (ride.ticket() > 0) {
                rides.add(new int[] {ride.npc(), ride.from(), ride.to()});
            }
        }
        for (Belief belief : mind.semantic().liveBeliefs()) {
            if (!belief.predicate().equals("ride_to") || !belief.subject().startsWith("portal:")) {
                continue;
            }
            int slash = belief.subject().indexOf('/');
            int npc = slash < 0 || !belief.subject().startsWith("npc:", slash + 1)
                    ? -1 : npcIdIn(belief.subject().substring(slash + 1));
            if (npc < 0 || Crossings.rideBy(npc).isPresent() || itemPrice(mind, "npc:" + npc).isEmpty()) {
                continue;
            }
            try {
                int from = Integer.parseInt(belief.subject().substring("portal:".length(), slash));
                int to = Integer.parseInt(belief.object().substring("map:".length()));
                rides.add(new int[] {npc, from, to});
            } catch (NumberFormatException | StringIndexOutOfBoundsException notAMap) {
                // not a ride between maps
            }
        }
        return rides;
    }

    /** Who it knows sells, or has handed over, a ride's ticket - never the one giving the ride. */
    private static Set<Integer> sellersOf(Mind mind, int itemId, int rideNpc) {
        Set<Integer> sellers = new HashSet<>();
        for (Belief belief : mind.semantic().liveBeliefs()) {
            if (belief.subject().equals("item:" + itemId) && belief.predicate().equals("given_by")) {
                sellers.add(npcIdIn(belief.object()));
            }
        }
        Crossings.rideBy(rideNpc).filter(ride -> ride.ticket() == itemId).ifPresent(ride -> sellers.add(ride.seller()));
        sellers.remove(rideNpc);
        sellers.remove(-1);
        return sellers;
    }

    /** Where a seller stands: where everybody knows, else where it last saw them. */
    private static Optional<String> whereSold(Mind mind, int seller) {
        for (Crossings.Ride ride : Crossings.RIDES) {
            if (ride.seller() == seller) {
                return Optional.of(KnownWorld.mapRef(ride.sellerMap()));
            }
        }
        return lastSeenIn(mind, "npc:" + seller);
    }

    /**
     * The nearest finisher of a quest under way, as {npc id, map}, among those it has seen and
     * can walk to - not one it is waiting on, has just offered the quest back to, or has given
     * up offering it to at this level.
     */
    private Optional<String[]> questToHandIn(Mind mind, WorldModel world, String here) {
        return questToHandIn(mind, world, here, true);
    }

    /**
     * As above; with {@code readyNow} false, also counting finishers it is waiting on or has
     * just offered a quest back to - business it still has here, if not this minute.
     */
    private Optional<String[]> questToHandIn(Mind mind, WorldModel world, String here, boolean readyNow) {
        Set<String> waiting = readyNow ? waitingOn(mind) : Set.of();
        Map<String, KnownWorld.Hop> reach = null;
        String[] best = null;
        int bestHops = Integer.MAX_VALUE;
        for (int quest : startedQuests(mind)) {
            int ender = QuestBoard.enderOf(quest);
            if (ender < 0 || waiting.contains("npc:" + ender) || (readyNow && !offWorriedCooldown(quest))
                    || givenUpAtThisLevel(quest, world.level())) {
                continue;
            }
            Optional<String> map = lastSeenIn(mind, "npc:" + ender);
            if (map.isEmpty()) {
                continue;
            }
            int hops = 0;
            if (!map.get().equals(here)) {
                if (reach == null) {
                    reach = knownWorld(mind).reachableFrom(here, Set.of());
                }
                KnownWorld.Hop hop = reach.get(map.get());
                if (hop == null) {
                    continue;
                }
                hops = hop.hops();
            }
            if (hops < bestHops) {
                bestHops = hops;
                best = new String[] {String.valueOf(ender), map.get()};
            }
        }
        return Optional.ofNullable(best);
    }

    /** Whether an NPC is known to take the agent somewhere other than here. */
    private static boolean takesYouAway(Mind mind, int npcId, String here) {
        String npc = "npc:" + npcId;
        return mind.semantic().liveBeliefs().stream()
                .anyMatch(b -> b.subject().equals(npc) && b.predicate().equals("takes_you_to")
                        && !b.object().equals(here));
    }

    /** A beginner's errand to somebody offering a calling that suits it: nothing beats it. */
    private static final int BEST_ERRAND = 3;

    /** Whether the errand held is to somebody about a calling. */
    private boolean errandForACalling;

    /** What a monster on the road is worth, as a share, on the way to a calling. */
    private static final double ON_THE_WAY = 0.3;

    /** What a calling elsewhere adds to leaving: more than any conversation here is worth. */
    private static final double CALLING_PULL = 1.0;

    /** A beginner's errand to somebody who named a calling's stats, offer not yet heard. */
    private static final int CALLING_ERRAND = 2;

    /**
     * How much a payable errand is worth running, or -1 for not at all.
     *
     * Past its first job anything payable will do. A beginner wants its calling: whoever
     * offers one that suits its temperament first; whoever named the stats a calling asks for
     * but has not yet said which, next, since going is how it finds out; anybody else after.
     * Somebody known to offer a calling that does not suit it is not worth the walk - until it
     * has gone so long without one that any will do.
     */
    private int errandRank(Mind mind, WorldModel world, Belief asked) {
        if (world.job() != 0) {
            return 0;
        }
        String npc = asked.subject();
        if (mind.semantic().liveBeliefs().stream()
                .anyMatch(b -> b.subject().equals(npc) && b.predicate().equals("sent_you_on"))) {
            return -1;      // it has done its part: sent the agent on to whoever gives the calling
        }
        Optional<String> calling = callingOfferedBy(mind, asked.subject());
        if (calling.isPresent()) {
            if (disposition.callingsThatSuit().contains(calling.get())) {
                return BEST_ERRAND;
            }
            return world.level() >= Disposition.ANY_CALLING_AFTER ? 1 : -1;
        }
        return STAT_ASKED.matcher(asked.object()).find() ? CALLING_ERRAND : 0;
    }

    /** The calling an NPC has been heard offering, if any. */
    private static Optional<String> callingOfferedBy(Mind mind, String npcRef) {
        return mind.semantic().liveBeliefs().stream()
                .filter(b -> b.subject().equals(npcRef) && b.predicate().equals("offers_calling"))
                .map(Belief::object)
                .findFirst();
    }

    /** Where somebody sent the agent, or its trainer when it has grown, and why. Null if nowhere. */
    private String sentMap;
    private String sentWhy;

    /** The last time the agent came to hold something it did not have, for going back to its trainer. */
    private long newThingSince = -1;
    private Set<Integer> held = Set.of();

    /** How long an instruction stays worth following. A few hours of play. */
    private static final long INSTRUCTION_LASTS = 20_000;

    /**
     * Follows the last instruction anyone gave it, and otherwise goes back to whoever trained it
     * once it has grown.
     *
     * An instruction is "npc:X sends_you_to map:M" or "... npc:P", written down from what an NPC
     * said. It holds until the agent has stood in that map, or spoken to that person, since
     * being told. The trainer is whoever it was talking to when its job changed: past level 30
     * in a first job, anything new since they last spoke - a level, something carried that was
     * not before - is a reason to go and see them. That is how a second job starts, and how it
     * ends, with the proof of the test in hand.
     */
    private void whereItWasSent(Mind mind, WorldModel world, String here, long now) {
        sentMap = null;
        sentWhy = null;
        sentByTrainer = false;
        noticeNewThings(world, now);

        // Carrying what its trainer gave it, taking it where the trainer said comes first: that
        // is what the trainer wants next. Asked the other way round, "back to the trainer" won
        // every few thousand ticks at level 30 whether or not there was anything new to show,
        // and the trainer only said "take the letter" again. Agent3 was back with Grendel every
        // five minutes, never long enough up the tree to reach the instructor at its top, and
        // Agent0 never once set off for the Road to the Dungeon with Athena Pierce's letter.
        if (deliverWhatTheTrainerGave(mind, world, here)) {
            return;
        }
        // Then grown enough to go back to its trainer, before anything else it was told: a
        // Warrior at 35 followed somebody's directions to the Free Market instead.
        if (backToTrainer(mind, world, here, true)) {
            return;
        }
        // Grown into its third job: to its chief, and on to whoever the chief sends it to.
        if (towardsThirdJob(mind, world, here, now)) {
            return;
        }
        // Told by a person to go and take passage from somewhere: that is where it is sent, and
        // nothing on the way is worth stopping for.
        if (travelOrder != null && !travelOrder.equals(here) && canGetTo(mind, here, travelOrder)) {
            sentMap = travelOrder;
            sentWhy = "where you were told to go and take passage";
            sentByTrainer = true;
            return;
        }

        // Every fresh instruction, newest first, for the first it can act on: one line can send
        // it both to somebody and to where they are, and the somebody may be a stranger whose
        // whereabouts it does not know - \"get this letter to the instructor, around West Rocky
        // Mountain IV\" was written down as both, and the newer pointed nowhere it knew.
        List<Belief> instructions = mind.semantic().liveBeliefs().stream()
                .filter(belief -> belief.predicate().equals("sends_you_to") && belief.subject().startsWith("npc:"))
                .filter(belief -> now - belief.lastSeen() < INSTRUCTION_LASTS)
                .sorted(Comparator.comparingLong(Belief::lastSeen).reversed())
                .toList();
        for (Belief instruction : instructions) {
            if (followed(mind, instruction.object(), instruction.lastSeen())) {
                continue;
            }
            // Somebody offering a ride there is not sending you there: the Henesys cab's list of
            // towns was written down as being sent to Lith Harbor, and a Bandit went there
            // ninety-one times, asking the cab again each time it came back.
            if (!ridesKnownFor(mind, instruction.subject()).isEmpty()) {
                continue;       // a cab's list of towns is offers, every line of it
            }
            // Levelling, only directions that lead somewhere: from its trainer, or from somebody
            // whose quest it has under way. Everybody who mentions a town was otherwise followed
            // there - a Bandit went from Lith Harbor to Perion to Ellinia on passing remarks.
            if (shortOfStats && !instruction.subject().equals(trainerOf(mind))
                    && !questBusinessWith(mind, instruction.subject())) {
                continue;
            }
            String target = instruction.object();
            Optional<String> map = target.startsWith("map:") ? Optional.of(target) : lastSeenIn(mind, target);
            if (map.isPresent() && canGetTo(mind, here, map.get())) {
                if (target.startsWith("npc:")) {
                    errandNpc = npcIdIn(target);
                }
                if (!map.get().equals(here)) {
                    sentMap = map.get();
                    sentWhy = "where " + instruction.subject() + " sent you";
                }
                // Sent by its trainer is the calling still: Dances with Balrog gave a Warrior
                // his letter for the instructor near Perion, and it stayed in town taking quests.
                sentByTrainer = instruction.subject().equals(trainerOf(mind));
                return;
            }
        }

        backToTrainer(mind, world, here, false);
    }

    /**
     * Whether a map can be walked to from here, as far as it knows. Somewhere behind an NPC's
     * warp - a Boss Rush resting room, the far side of a one-way ferry - is not an errand.
     */
    private boolean canGetTo(Mind mind, String here, String map) {
        return map.equals(here)
                || knownWorld(mind).reachableFrom(here, Set.of()).containsKey(map);
    }

    /**
     * Carrying something its trainer gave it, takes it to whoever the trainer sent it to - for
     * as long as it is carried. A Warrior died on the way to the instructor with Dances with
     * Balrog's letter in its bag; being sent there was "done" once it had stood in the map, so
     * nothing took it back, and it went off to hand in quests in Lith Harbor.
     */
    private boolean deliverWhatTheTrainerGave(Mind mind, WorldModel world, String here) {
        String trainer = trainerOf(mind);
        int job = world.job();
        if (trainer == null || job <= 0 || job % 100 != 0) {
            return false;
        }
        boolean carrying = mind.semantic().liveBeliefs().stream()
                .anyMatch(b -> b.predicate().equals("given_by") && b.object().equals(trainer)
                        && itemIdIn(b.subject()) > 0 && world.inventory().count(itemIdIn(b.subject())) > 0);
        if (!carrying) {
            return false;
        }
        for (Belief sent : mind.semantic().liveBeliefs()) {
            if (!sent.subject().equals(trainer) || !sent.predicate().equals("sends_you_to")
                    || !sent.object().startsWith("npc:")) {
                continue;
            }
            Optional<String> map = lastSeenIn(mind, sent.object());
            if (map.isEmpty() || !canGetTo(mind, here, map.get())) {
                continue;
            }
            errandNpc = npcIdIn(sent.object());
            if (!map.get().equals(here)) {
                sentMap = map.get();
                sentWhy = "to take what your trainer gave you to " + sent.object();
            }
            sentByTrainer = true;
            return true;
        }
        return false;
    }

    /** Whether it has grown enough since its trainer last spoke to it to go back; sets the errand if so. */
    private boolean backToTrainer(Mind mind, WorldModel world, String here, boolean levelOnly) {
        Belief trainedBy = null;
        for (Belief belief : mind.semantic().liveBeliefs()) {
            if (belief.subject().equals("self") && belief.predicate().equals("trained_by")
                    && (trainedBy == null || belief.lastSeen() > trainedBy.lastSeen())) {
                trainedBy = belief;
            }
        }
        int job = world.job();
        if (trainedBy == null || job <= 0 || job % 100 != 0 || world.level() < 30) {
            return false;
        }
        long grewAt = levelOnly ? levelReachedAt(mind) : Math.max(levelReachedAt(mind), newThingSince);
        long heard = lastHeardFrom(mind, trainedBy.object());
        // Still in the first job at the level for the next, the trainer is worth going back to
        // once in a while even with nothing new: a test failed or a letter lost is started
        // again there, and a Thief that came out of its test without the proof wandered.
        boolean dueAgain = levelOnly && world.level() >= 30 && now() - heard >= TRAINER_AGAIN;
        if (heard >= grewAt && !dueAgain) {
            return false;   // nothing new to show them since they last spoke
        }
        Optional<String> map = lastSeenIn(mind, trainedBy.object());
        if (map.isEmpty()) {
            return false;
        }
        errandNpc = npcIdIn(trainedBy.object());
        if (!map.get().equals(here)) {
            sentMap = map.get();
            sentWhy = TRAINER_WHY;
        }
        return true;
    }

    /**
     * At level 70 in a second job, goes to its family's chief in El Nath, and from there to
     * whoever the chief last sent it to, until it has heard from them since.
     *
     * Where the chief stands is the one thing given rather than found (see {@link ThirdJob});
     * who he sends it to next is what he says, written down like any other instruction. That
     * is its second-job instructor first - "Remember #p1052001# from Kerning City? Go see
     * him" - and the rest of the test after. The clone the instructor sets it, nobody says
     * where, so that is given too, and the necklace earned from it goes back to the chief.
     */
    private boolean towardsThirdJob(Mind mind, WorldModel world, String here, long now) {
        if (!ThirdJob.due(world.job(), world.level())) {
            return false;
        }
        String chief = "npc:" + ThirdJob.chiefFor(world.job());
        // The necklace in hand is the strength half passed, and goes to the chief. Written down,
        // because the chief takes it: with it gone, nothing else says the clone is behind it.
        if (world.inventory().count(ThirdJob.NECKLACE) > 0) {
            mind.saw("self", "earned", "item:" + ThirdJob.NECKLACE, now);
            String room = lastSeenIn(mind, chief).orElse(ThirdJob.CHIEFS_ROOM);
            return goForThirdJob(mind, here, room, npcIdIn(chief), NECKLACE_WHY);
        }
        Belief sentOn = null;
        for (Belief belief : mind.semantic().about(chief)) {
            if (belief.predicate().equals("sends_you_to") && belief.object().startsWith("npc:")
                    && (sentOn == null || belief.lastSeen() > sentOn.lastSeen())) {
                sentOn = belief;
            }
        }
        if (sentOn != null) {
            long heardAt = lastHeardFrom(mind, sentOn.object());
            if (heardAt >= sentOn.lastSeen()) {
                return towardsTheClone(mind, world, here, sentOn.object(), heardAt);
            }
            Optional<String> map = lastSeenIn(mind, sentOn.object());
            if (map.isEmpty()) {
                return false;
            }
            return goForThirdJob(mind, here, map.get(), npcIdIn(sentOn.object()),
                    "where " + chief + " sent you for your third job");
        }
        String room = lastSeenIn(mind, chief).orElse(ThirdJob.CHIEFS_ROOM);
        return goForThirdJob(mind, here, room, npcIdIn(chief), THIRD_JOB_WHY);
    }

    /**
     * Someone to see for the third job, there or - across a sea it knows no way over on foot -
     * by whoever's ride lands nearest. Arec sent Agent2 to the Dark Lord in Kerning City, and
     * with no walk from El Nath to Victoria Island it knew of, being sent there was never
     * offered as a place to go: it went back to hunting around El Nath.
     */
    private boolean goForThirdJob(Mind mind, String here, String map, int npc, String why) {
        sentByTrainer = true;
        if (!canGetTo(mind, here, map)) {
            cutOffFrom.add(map);
            return true;
        }
        errandNpc = npc;
        if (!map.equals(here)) {
            sentMap = map;
            sentWhy = why;
        }
        return true;
    }

    static final String THIRD_JOB_WHY = "your chief, for your third job";
    static final String NECKLACE_WHY = "your chief, with the necklace for your third job";
    static final String CLONE_WHY = "the Door of Dimension, to your clone for your third job";
    static final String CHARM_WHY = "back with the charm for your third job";
    static final String DOOR_SHUT_WHY = "back to whoever set the test: the Door of Dimension let you nowhere";

    /**
     * After the instructor, the strength half of the test: through the family's Door of
     * Dimension to the clone, and the charm it drops back to the instructor.
     *
     * Hearing from the instructor used to end the errand, on the grounds that whatever they said
     * next would be the next one. What they say next names nowhere and nobody, so there was no
     * next one: see {@link ThirdJob}. Not once the necklace has been earned, though - by then
     * whoever the chief last sent it to is somebody else, for the other half.
     */
    private boolean towardsTheClone(Mind mind, WorldModel world, String here, String instructor,
                                    long heardAt) {
        String door = ThirdJob.doorFor(world.job());
        if (door == null || earned(mind, ThirdJob.NECKLACE)) {
            return false;
        }
        if (ThirdJob.isClonesRoom(world.mapId())) {
            return false;       // in with the clone: the fight is for the reflexes, not a walk
        }
        Optional<String> instructorsRoom = lastSeenIn(mind, instructor);
        if (world.inventory().count(ThirdJob.CHARM) > 0) {
            return instructorsRoom.isPresent()
                    && goForThirdJob(mind, here, instructorsRoom.get(), npcIdIn(instructor), CHARM_WHY);
        }
        // The door opens only for somebody the instructor has set the test, and says nothing
        // either way. Found silent since the instructor last spoke, it is the instructor to see
        // again, who sets the test or says what is missing.
        if (instructorsRoom.isPresent() && doorSilentSince(mind, door, heardAt)) {
            return goForThirdJob(mind, here, instructorsRoom.get(), npcIdIn(instructor), DOOR_SHUT_WHY);
        }
        return goForThirdJob(mind, here, door, ThirdJob.DOOR, CLONE_WHY);
    }

    /** Whether the agent has ever earned this: carried it, before handing it on. */
    private static boolean earned(Mind mind, int itemId) {
        String item = "item:" + itemId;
        return mind.semantic().about("self").stream()
                .anyMatch(b -> b.predicate().equals("earned") && b.object().equals(item));
    }

    /**
     * Whether this agent has itself found its own Door of Dimension silent, in that door's
     * map, since the given tick. Nobody else's word for it counts, and nor does any other door.
     */
    static boolean doorSilentSince(Mind mind, String doorMap, long since) {
        return mind.semantic().about("npc:" + ThirdJob.DOOR).stream()
                .anyMatch(b -> b.predicate().equals(DOOR_SILENT_IN)
                        && b.object().equals(doorMap)
                        && b.provenance() == Belief.Provenance.FIRST_HAND
                        && b.lastSeen() > since);
    }

    /** Whether an instruction heard at a tick has been carried out since. */
    private static boolean followed(Mind mind, String target, long heardAt) {
        if (target.startsWith("map:")) {
            for (Belief belief : mind.semantic().all()) {
                if (belief.subject().equals("self") && belief.predicate().equals("in_map")
                        && belief.object().equals(target) && belief.lastSeen() >= heardAt) {
                    return true;
                }
            }
            return false;
        }
        return lastHeardFrom(mind, target) >= heardAt;
    }

    /**
     * When this NPC last spoke to the agent itself, or -1: the last conversation the belief
     * rests on, not when it was last told so. Being told where somebody talks refreshes the
     * belief too, and an agent hears its own whispers back - Agent1, sent by Tylus to Dances
     * with Balrog, heard itself say "npc:1022000 talks_in map:102000003" in Orbis, took that for
     * having spoken to him, and never set off for Perion.
     */
    static long lastHeardFrom(Mind mind, String npc) {
        long last = -1;
        for (Belief belief : mind.semantic().liveBeliefs()) {
            if (belief.subject().equals(npc) && belief.predicate().equals("talks_in")
                    && belief.provenance() == Belief.Provenance.FIRST_HAND) {
                for (long id : belief.supportedBy()) {
                    Optional<agents.memory.Episode> seen = mind.episodic().byId(id);
                    if (seen.isPresent() && !wordOfMouth(seen.get().observation())) {
                        last = Math.max(last, seen.get().tick());
                    }
                }
            }
        }
        return last;
    }

    /** Whether what this belief says was said by its subject, not only passed on by somebody else. */
    private static boolean namedByThemselves(Mind mind, Belief belief) {
        for (long id : belief.supportedBy()) {
            Optional<agents.memory.Episode> seen = mind.episodic().byId(id);
            if (seen.isPresent() && !wordOfMouth(seen.get().observation())) {
                return true;
            }
        }
        return false;
    }

    /** Something somebody said, not something that happened in front of it. */
    private static boolean wordOfMouth(agents.percept.Observation observation) {
        String type = observation instanceof agents.percept.Observation.Recalled recalled
                ? recalled.type() : observation.getClass().getSimpleName();
        return type.equals("WhisperHeard") || type.equals("ChatHeard");
    }

    /** When the agent reached the level it is at now. */
    private static long levelReachedAt(Mind mind) {
        for (Belief belief : mind.semantic().liveBeliefs()) {
            if (belief.subject().equals("self") && belief.predicate().equals("level")) {
                return belief.firstSeen();
            }
        }
        return -1;
    }

    /** Keeps the tick at which something new last turned up in its bags. */
    private void noticeNewThings(WorldModel world, long now) {
        if (!world.inventory().known()) {
            return;
        }
        Set<Integer> carried = new HashSet<>();
        for (int type = agents.percept.Item.EQUIP; type <= agents.percept.Item.ETC; type++) {
            for (agents.percept.Item item : world.inventory().carried(type)) {
                carried.add(item.itemId());
            }
        }
        if (!held.isEmpty() && !held.containsAll(carried)) {
            newThingSince = now;
        }
        held = carried;
    }

    /**
     * Whether what an NPC asked for is something the agent now has.
     *
     * The condition is free text, because it came back from a model reading the NPC's own
     * words, so this reads what it can out of it and takes silence for consent. An
     * unparseable condition means the agent goes back and asks - which is what a player does
     * when they half-remember being told to come back later, and costs one conversation.
     */
    /**
     * Whether what was asked for is in hand, items included: "30 item:4031013" is thirty of
     * that item, counted in the bags.
     */
    static boolean canPay(String asked, int level, int mesos, java.util.function.IntUnaryOperator itemCount) {
        Matcher wantsItems = ITEMS_ASKED.matcher(asked);
        while (wantsItems.find()) {
            if (itemCount.applyAsInt(Integer.parseInt(wantsItems.group(2))) < Integer.parseInt(wantsItems.group(1))) {
                return false;
            }
        }
        return canPay(asked, level, mesos);
    }

    private static final Pattern ITEMS_ASKED = Pattern.compile("(\\d+) item:(\\d+)");

    /**
     * Whether the agent has the stats a condition names: "level 10, DEX 25" is not met at
     * level ten with four DEX, and going back to ask at level ten anyway is a walk back to the
     * Bowman's statue every few minutes for a fighter that will never have the DEX.
     */
    static boolean hasTheStats(String asked, java.util.function.ToIntFunction<String> stat) {
        Matcher wants = STAT_ASKED.matcher(asked);
        while (wants.find()) {
            int have = stat.applyAsInt(wants.group(1).toUpperCase());
            if (have >= 0 && have < Integer.parseInt(wants.group(2))) {
                return false;
            }
        }
        return true;
    }

    private static final Pattern STAT_ASKED = Pattern.compile("\\b(STR|DEX|INT|LUK)\\s+(\\d+)", Pattern.CASE_INSENSITIVE);

    static boolean canPay(String asked, int level, int mesos) {
        // Only a condition it can check is one it can meet. Taking an unreadable one for met
        // sent agents back, every few minutes, to anybody the model had noted as wanting
        // "class selection options" or "No specific requirement stated" - Agent1 walked to
        // Southperry thirteen times in an hour - and never once got anything for it.
        if (!isConcrete(asked)) {
            return false;
        }
        Matcher wantsLevel = LEVEL_ASKED.matcher(asked);
        if (wantsLevel.find() && level < Integer.parseInt(wantsLevel.group(1))) {
            return false;
        }
        Matcher wantsMesos = MESOS_ASKED.matcher(asked);
        return !wantsMesos.find()
                || mesos >= Integer.parseInt(wantsMesos.group(1).replace(",", ""));
    }

    /** A level, a sum of mesos or a number of an item: something the agent can count. */
    public static boolean isConcrete(String asked) {
        return LEVEL_ASKED.matcher(asked).find() || MESOS_ASKED.matcher(asked).find()
                || ITEMS_ASKED.matcher(asked).find();
    }

    private static final Pattern LEVEL_ASKED =
            Pattern.compile("(?:level|lv\\.?)\\s*(\\d+)", Pattern.CASE_INSENSITIVE);
    private static final Pattern MESOS_ASKED =
            Pattern.compile("(\\d[\\d,]*)\\s*mesos?", Pattern.CASE_INSENSITIVE);

    /** What the agent last knew about its own purse, which the server tells it as a stat. */
    private static int mesosHeld(Mind mind) {
        return mind.semantic().liveBeliefs().stream()
                .filter(b -> b.subject().equals("self") && b.predicate().equals("meso"))
                .map(Belief::object)
                .findFirst()
                .map(held -> {
                    try {
                        return Integer.parseInt(held);
                    } catch (NumberFormatException notANumber) {
                        return 0;
                    }
                })
                .orElse(0);
    }

    /** The map an NPC was last perceived in, whether by seeing it or by talking to it. */
    private static Optional<String> lastSeenIn(Mind mind, String npcRef) {
        return mind.semantic().about(npcRef).stream()
                .filter(b -> b.predicate().equals("present_in") || b.predicate().equals("talks_in"))
                .map(Belief::object)
                .findFirst();
    }

    private static int npcIdIn(String npcRef) {
        try {
            return Integer.parseInt(npcRef.substring("npc:".length()));
        } catch (NumberFormatException notAnId) {
            return -1;
        }
    }

    /** Where a door goes when walking into it does nothing at all. */
    private static final String NOWHERE = KnownWorld.NOWHERE;

    private static String portalRef(int mapId, String name) {
        return KnownWorld.portalRef(mapId, name);
    }
}
