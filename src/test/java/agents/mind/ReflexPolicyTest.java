package agents.mind;

import agents.Mind;
import agents.percept.Observation;
import agents.trace.Trace;
import agents.world.KnownWorld;
import agents.world.Navigator;
import agents.world.QuestBoard;
import agents.world.WorldModel;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.awt.Point;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Random;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ReflexPolicyTest {

    @TempDir
    Path traceDir;

    private Mind mind;
    private WorldModel world;
    private final Policy policy = new ReflexPolicy(new Random(1), Disposition.FIGHTER);

    @BeforeEach
    void setUp() {
        mind = new Mind("Test", Trace.toFile(traceDir.resolve("t.jsonl"), "Test"));
        world = new WorldModel();
        world.update(new Observation.MapEntered(1, 10000, 0));
        world.movedTo(new Point(0, 0));
    }

    @Test
    void hitsWhatIsWithinReach() {
        world.update(new Observation.MonsterAppeared(2, 9001, 100100, new Point(20, 0)));

        Intent intent = policy.decide(mind, world, 2).intent();

        assertEquals(9001, assertInstanceOf(Intent.Attack.class, intent).objectId());
    }

    @Test
    void walksTowardsWhatIsTooFarToHit() {
        world.update(new Observation.MonsterAppeared(2, 9001, 100100, new Point(400, 0)));

        Intent intent = policy.decide(mind, world, 2).intent();

        assertEquals(new Point(400, 0), assertInstanceOf(Intent.MoveTo.class, intent).destination());
    }

    /**
     * The whole point of dispositions: put the same monster in front of two agents and they
     * do different things, so they end up knowing different things.
     */
    @Test
    void aWandererWillNotCrossTheMapForAFight() {
        world.update(new Observation.MonsterAppeared(2, 9001, 100100, new Point(400, 0)));
        Policy wanderer = new ReflexPolicy(new Random(1), Disposition.WANDERER);

        Intent intent = wanderer.decide(mind, world, 2).intent();

        // Where it goes instead is its own business - wandering, or off to a door. The claim
        // is only that it does not cross the map for a fight. It used to have to be a wander,
        // because nothing else could win; now heading for the exit is an honest answer too.
        Point destination = assertInstanceOf(Intent.MoveTo.class, intent).destination();
        org.junit.jupiter.api.Assertions.assertNotEquals(new Point(400, 0), destination,
                "a wanderer has better things to do than chase something that far away");
    }

    /**
     * The same wanderer, the same monster across the map - but Shanks wants 150 mesos for the
     * ferry and it has 16. Earning the fare is worth the walk.
     */
    @Test
    void aWandererShortOfTheFareGoesHunting() {
        world.update(new Observation.MonsterAppeared(2, 9001, 100100, new Point(400, 0)));
        world.update(new Observation.InventoryShown(2, 16, Map.of(1, 24, 2, 24, 3, 24, 4, 24, 5, 24), List.of()));
        mind.take(new Observation.MapEntered(1, 10000, 0));
        mind.hear("npc:22000", "wants_first", "150 mesos", 1);
        Policy wanderer = new ReflexPolicy(new Random(1), Disposition.WANDERER);

        Intent intent = wanderer.decide(mind, world, 2).intent();

        assertEquals(new Point(400, 0), assertInstanceOf(Intent.MoveTo.class, intent).destination(),
                "short of the fare, the monster is worth the walk");
        assertTrue(ReflexPolicy.shortOfMoney(mind, world));
    }

    @Test
    void picksUpWhatIsUnderfootBeforeFighting() {
        world.update(new Observation.MonsterAppeared(2, 9001, 100100, new Point(20, 0)));
        world.update(new Observation.DropAppeared(3, 9500, 2000000, false, new Point(5, 0)));

        Intent intent = policy.decide(mind, world, 3).intent();

        assertEquals(9500, assertInstanceOf(Intent.PickUp.class, intent).objectId());
    }

    /**
     * The agent reads its own beliefs to know what it owes, and goes back to offer without
     * any idea what the quest asked for. Quest 1031 is ended by npc 2100.
     */
    @Test
    void goesBackToHandInAQuestItStarted() {
        mind.take(new Observation.QuestStateChanged(2, 1031, 1));
        world.update(new Observation.NpcAppeared(3, 7001, 2100, new Point(20, 0)));

        Intent intent = new ReflexPolicy(new Random(1), Disposition.TALKER)
                .decide(mind, world, 3).intent();

        Intent.CompleteQuest handIn = assertInstanceOf(Intent.CompleteQuest.class, intent);
        assertEquals(1031, handIn.questId());
        assertEquals(2100, handIn.npcId());
    }

    /** Pio's recycled goods come out of the boxes in Amherst; a box in sight, with a quest on, gets broken. */
    @Test
    void breaksABoxWithAQuestUnderWay() {
        mind.take(new Observation.QuestStateChanged(2, 1008, 1));
        world.update(new Observation.ReactorAppeared(3, 8001, 2001, 0, new Point(10, 0)));

        Intent intent = new ReflexPolicy(new Random(1), Disposition.FORAGER).decide(mind, world, 3).intent();

        assertEquals(8001, assertInstanceOf(Intent.HitReactor.class, intent).objectId());
    }

    /**
     * Roger, who finishes the apple quest, is a map away: that is an errand. Nothing took
     * agents back to whoever they owed, so they only finished what they stumbled on.
     */
    @Test
    void goesToWhoeverFinishesAQuestItHasGoing() {
        aJunction();
        mind.take(new Observation.QuestStateChanged(4, 1021, 1));
        mind.saw("npc:2000", "present_in", "map:20000", 4);
        world.update(new Observation.MapEntered(5, 10000, 0));
        ReflexPolicy policy = new ReflexPolicy(new Random(1), Disposition.WANDERER);
        policy.decide(mind, world, 6);

        assertEquals("map:20000", policy.errandMap());
    }

    /**
     * Shanks's ferry is a quest: taking it takes the fare and sails. With Roger's quest still
     * to finish a map away, the ferry quest is not taken.
     */
    @Test
    void doesNotTakeTheFerryQuestWithAQuestToFinishOnFoot() {
        aJunction();
        mind.take(new Observation.QuestStateChanged(4, 1021, 1));
        mind.saw("npc:2000", "present_in", "map:20000", 4);
        mind.saw("npc:22000", "takes_you_to", "map:104000000", 4);
        mind.saw("npc:22000", "talks_in", "map:10000", 4);       // heard him already
        world.update(new Observation.MapEntered(5, 10000, 0));
        world.update(new Observation.NpcAppeared(5, 7022, 22000, new Point(20, 0)));
        ReflexPolicy policy = new ReflexPolicy(new Random(1), Disposition.WANDERER);

        for (int t = 6; t < 12; t++) {
            assertFalse(policy.decide(mind, world, t).intent() instanceof Intent.StartQuest,
                    "the ferry waits while Roger can still be walked to");
        }
    }

    /** Roger is waiting for his apple to be eaten; the quest is offered back once it has been. */
    @Test
    void doesNotHandInWhileTheNpcIsWaitingOnIt() {
        mind.take(new Observation.QuestStateChanged(2, 1021, 1));
        mind.infer("npc:2000", "waiting_on", "you to use something", 2);
        world.update(new Observation.NpcAppeared(3, 7003, 2000, new Point(20, 0)));
        Policy talker = new ReflexPolicy(new Random(1), Disposition.TALKER);

        assertFalse(talker.decide(mind, world, 3).intent() instanceof Intent.CompleteQuest);

        mind.infer("npc:2000", "waiting_on", "nothing", 4);
        Intent.CompleteQuest handIn = assertInstanceOf(Intent.CompleteQuest.class,
                talker.decide(mind, world, 5).intent());
        assertEquals(1021, handIn.questId());
    }

    @Test
    void doesNotHandInToAnNpcWhoCannotTakeIt() {
        mind.take(new Observation.QuestStateChanged(2, 1031, 1));
        // 2101 gives quest 1031 out; 2100 is the one who takes it back.
        world.update(new Observation.NpcAppeared(3, 7002, 2101, new Point(20, 0)));

        Intent intent = new ReflexPolicy(new Random(1), Disposition.TALKER)
                .decide(mind, world, 3).intent();

        org.junit.jupiter.api.Assertions.assertFalse(intent instanceof Intent.CompleteQuest);
    }

    /**
     * Heena, once heard, still has quest 1000 to give, and Sera - a stranger across the map -
     * is the one who finishes it. Strangers first took every agent to Sera, and nobody ever
     * came back to ask Heena for the quest Sera was waiting on.
     */
    @Test
    void asksForAQuestBeforeGoingToMeetAStranger() {
        mind.take(new Observation.DialogueShown(2, 2101, "Are you done with your training?", 1));
        world.update(new Observation.NpcAppeared(3, 7002, 2101, new Point(20, 0)));
        world.update(new Observation.NpcAppeared(3, 7001, 2100, new Point(700, 0)));

        Intent intent = new ReflexPolicy(new Random(1), Disposition.TALKER)
                .decide(mind, world, 4).intent();

        Intent.StartQuest asked = assertInstanceOf(Intent.StartQuest.class, intent);
        assertEquals(2101, asked.npcId());
    }

    /**
     * A quest given up because it walled the agent in is not asked for again until it has
     * grown: Tangyoon's milk quest sends whoever takes it into the stable it just got out of.
     */
    @Test
    void doesNotAskAgainForAQuestThatWalledItIn() {
        mind.take(new Observation.DialogueShown(2, 2101, "Are you done with your training?", 1));
        mind.infer("quest:1000", "walled_you_in_at_level", "0", 2);
        world.update(new Observation.NpcAppeared(3, 7002, 2101, new Point(20, 0)));

        Intent intent = new ReflexPolicy(new Random(1), Disposition.TALKER)
                .decide(mind, world, 4).intent();

        assertFalse(intent instanceof Intent.StartQuest quest && quest.questId() == 1000);
    }

    /**
     * Mushroom Town is known by heart from birth, so it is stale the moment an agent arrives.
     * A wanderer walked out of it past Heena without asking her for anything. A quest on offer
     * in sight is not a map worn out.
     */
    @Test
    void aWandererDoesNotLeaveWhileSomebodyHereHasAQuestToGive() {
        world.movedTo(new Point(1300, 125));
        mind.take(new Observation.DialogueShown(2, 2101, "Are you done with your training?", 1));
        world.update(new Observation.NpcAppeared(3, 7002, 2101, new Point(130, 305)));
        Policy wanderer = new ReflexPolicy(new Random(1), Disposition.WANDERER);
        Set<Point> doors = new java.util.HashSet<>();
        world.portals().forEach(door -> doors.add(door.position()));

        for (int tick = 4; tick < 150; tick++) {
            Intent intent = wanderer.decide(mind, world, tick).intent();
            assertFalse(intent instanceof Intent.EnterPortal, "left at decision " + tick);
            if (intent instanceof Intent.MoveTo move) {
                assertFalse(doors.contains(move.destination()),
                        "set off for a door at decision " + tick + " with Heena's quest not asked for");
            }
        }
    }

    /** An NPC who spoke after the agent last tried a door is who moved it, not the door. */
    @Test
    void doesNotBlameADoorForAnNpcsWarp() {
        List<agents.memory.Episode> talkedAfter = List.of(
                new agents.memory.Episode(1, 100, new Observation.DialogueShown(100, 2002000,
                        "Do you want to get out of Happyville?", 1)));

        assertTrue(ReflexPolicy.movedByConversation(talkedAfter, 98));
        assertFalse(ReflexPolicy.movedByConversation(talkedAfter, 101), "the door came after the talking");
    }

    /**
     * Somewhere with no working door and nothing to hunt, the people are the only way on.
     * Three agents wandered Happyville for hours, having heard everybody once, waiting out a
     * cooldown meant for places with something else to do.
     */
    @Test
    void asksAgainSoonWhenThereIsNoOtherWayOn() {
        world.update(new Observation.MapEntered(1, 1020100, 0));
        world.movedTo(new Point(0, 0));
        assertTrue(agents.world.MapGeometry.usablePortalsIn(1020100).isEmpty(), "a room with no way out on foot");
        mind.take(new Observation.DialogueShown(2, 12345, "Do you want to get out of here?", 1));
        world.update(new Observation.NpcAppeared(3, 7009, 12345, new Point(0, 0)));
        Policy talker = new ReflexPolicy(new Random(1), Disposition.WANDERER);

        int asked = 0;
        for (int tick = 4; tick < 400; tick++) {
            if (talker.decide(mind, world, tick).intent() instanceof Intent.TalkTo) {
                asked++;
            }
        }

        assertTrue(asked >= 3, "asked only " + asked + " times in 400 decisions with nothing else to do");
        assertTrue(mind.semantic().liveBeliefs().stream().anyMatch(b -> b.subject().equals("map:1020100")
                && b.predicate().equals("nothing_to_do")), "and it remembers there was nothing to do here");
    }

    /** A quest never taken back is not offered back for ever; it waits for the agent to grow. */
    @Test
    void stopsOfferingBackAQuestThatIsNeverTaken() {
        mind.take(new Observation.QuestStateChanged(2, 1031, 1));
        world.update(new Observation.NpcAppeared(3, 7001, 2100, new Point(20, 0)));
        Policy talker = new ReflexPolicy(new Random(1), Disposition.TALKER);

        int offered = 0;
        for (int tick = 4; tick < 5000; tick++) {
            if (talker.decide(mind, world, tick).intent() instanceof Intent.CompleteQuest) {
                offered++;
            }
        }

        assertEquals(3, offered, "three tries at this level, then wait to grow");
    }

    /** A walk back that never arrives counts as offers not taken, and is given up the same way. */
    @Test
    void stopsWalkingBackToSomebodyItNeverReaches() {
        // Everything npc 2100 takes back, as the medal NPC takes back a dozen: given up one at
        // a time, each would be a walk of its own.
        for (int questId : agents.world.QuestBoard.endedBy(2100)) {
            mind.take(new Observation.QuestStateChanged(2, questId, 1));
        }
        world.update(new Observation.NpcAppeared(3, 7001, 2100, new Point(3000, 0)));
        Policy talker = new ReflexPolicy(new Random(1), Disposition.TALKER);

        int walkedBack = 0;
        for (int tick = 4; tick < 5000; tick++) {
            if ("go back to the one I owe something".equals(talker.decide(mind, world, tick).goal())) {
                walkedBack++;
            }
        }

        assertTrue(walkedBack <= ReflexPolicy.WALK_BACK_TRIES * 3,
                "walked back " + walkedBack + " times without ever getting there");
    }

    /** Inside a job test the one who sets it is not greeted over and over; the monsters are the point. */
    @Test
    void doesNotChatInsideAJobTest() {
        // Three of Roger's apples in the bag, which he once asked for: not what the test wants.
        mind.saw("Roger", "wants_first", "3 item:2010000", 1);
        mind.saw("Magician Job Instructor", "wants_first", "30 item:4031013", 1);
        world.update(new Observation.MapEntered(2, 108000200, 0));
        world.update(new Observation.InventoryShown(2, 0, java.util.Map.of(1, 24, 2, 24, 3, 24, 4, 24, 5, 24),
                List.of(new agents.percept.Item(agents.percept.Item.USE, 1, 2010000, 3, null),
                        new agents.percept.Item(agents.percept.Item.USE, 2, 2000000, 50, null))));
        world.movedTo(new Point(0, 0));
        world.update(new Observation.NpcAppeared(3, 7005, 1072005, new Point(20, 0)));
        Policy talker = new ReflexPolicy(new Random(1), Disposition.TALKER);

        for (int tick = 4; tick < 200; tick++) {
            assertFalse(talker.decide(mind, world, tick).intent() instanceof Intent.TalkTo,
                    "greeted the test's NPC with nothing to hand in");
        }
    }

    /** Level ten is not enough when DEX 25 was asked for too. */
    @Test
    void doesNotGoBackForACallingItHasNotTheStatsFor() {
        java.util.Map<String, Integer> fighter = java.util.Map.of("STR", 45, "DEX", 4);

        assertFalse(ReflexPolicy.hasTheStats("level 10, DEX 25", s -> fighter.getOrDefault(s, -1)));
        assertTrue(ReflexPolicy.hasTheStats("level 10, STR 35", s -> fighter.getOrDefault(s, -1)));
        assertTrue(ReflexPolicy.hasTheStats("level 10", s -> fighter.getOrDefault(s, -1)));
    }

    /**
     * The Hall of Thieves has the way back and a door that leads nowhere. Having bounced, the
     * agent struck off the way back as going back, and the dead door as dead, and wandered the
     * room for over an hour with no door at all.
     */
    @Test
    void goesBackTheWayItCameWhenEveryOtherDoorIsDead() {
        mind.take(new Observation.MapEntered(1, 103000008, 0));
        mind.infer("portal:103000008/out00", "leads_to", "map:103000003", 1);
        mind.infer("portal:103000008/in00", "leads_to", "nowhere", 1);
        mind.take(new Observation.MapEntered(2, 103000008, 0));
        mind.infer("portal:103000008/in00", "leads_to", "nowhere", 2);
        mind.infer("portal:103000003/in00", "leads_to", "map:103000008", 2);
        Policy fighter = new ReflexPolicy(new Random(1), Disposition.FIGHTER);
        long tick = 3;
        for (int map : new int[] {103000003, 103000008, 103000003, 103000008}) {
            world.update(new Observation.MapEntered(tick, map, 0));
            world.movedTo(new Point(-25, 157));
            fighter.decide(mind, world, tick++);
        }

        boolean headingOut = false;
        for (int i = 0; i < 400 && !headingOut; i++) {
            Intent intent = fighter.decide(mind, world, tick++).intent();
            headingOut = intent instanceof Intent.EnterPortal
                    || (intent instanceof Intent.MoveTo move && move.destination().equals(new Point(310, 154)));
        }
        assertTrue(headingOut, "the way back is better than no way at all");
    }

    /** Rethinking drops what it gave up on, so the way out is tried again. */
    @Test
    void rethinkingTriesAgainWhatItGaveUpOn() {
        mind.take(new Observation.MapEntered(1, 103000008, 0));
        mind.infer("portal:103000008/out00", "leads_to", "map:103000003", 1);
        world.update(new Observation.MapEntered(2, 103000008, 0));
        world.movedTo(new Point(-25, 157));
        ReflexPolicy fighter = new ReflexPolicy(new Random(1), Disposition.FIGHTER);
        Point door = new Point(310, 154);

        long tick = 3;
        boolean setOff = false;
        boolean gaveUp = false;
        for (int i = 0; i < 2000 && !gaveUp; i++) {     // it never moves, so it never arrives
            Intent intent = fighter.decide(mind, world, tick++).intent();
            boolean towardsDoor = intent instanceof Intent.MoveTo move && move.destination().equals(door);
            setOff |= towardsDoor;
            gaveUp = setOff && !towardsDoor;
        }
        assertTrue(gaveUp, "a journey that gets nowhere is given up");

        fighter.rethink();
        Intent again = fighter.decide(mind, world, tick).intent();
        assertTrue(again instanceof Intent.MoveTo move
                        && (move.destination().equals(door) || move.destination().equals(new Point(-328, 156))),
                "and after rethinking it sets off for a way out again: " + again);
    }

    /**
     * In Sleepy Dungeon II, one monster straight overhead on the ledge at y=1995, reached by
     * the ladder at the west end, and one further off across its own floor: it goes for the
     * one it can walk to.
     */
    @Test
    void theMonsterNearestByTheWayThereIsTheOneGoneFor() {
        world.update(new Observation.MapEntered(2, 105040302, 0));
        world.movedTo(new Point(300, 2295));
        Point overhead = new Point(320, 1995);
        Point acrossTheFloor = new Point(-200, 2295);
        world.update(new Observation.MonsterAppeared(3, 9001, 100100, overhead));
        world.update(new Observation.MonsterAppeared(3, 9002, 100100, acrossTheFloor));
        ReflexPolicy policy = new ReflexPolicy(new Random(1), Disposition.FIGHTER);

        Policy.Decision decision = policy.decide(mind, world, 4);

        assertEquals("get closer to the thing I can see", decision.goal());
        assertEquals(acrossTheFloor, ((Intent.MoveTo) decision.intent()).destination());
    }

    /**
     * Penguin's Playground is water. Agent2 came in at the bottom, every Pepe on a ledge
     * above, judged each one by the walk up - there is none - and left by the door it came in
     * at, for hours. Swimming, the nearest is simply nearest.
     */
    @Test
    void inWaterAMonsterOverheadIsGoneAfter() {
        int playground = 230010001;
        assertTrue(agents.world.MapGeometry.isSwim(playground));
        world.update(new Observation.MapEntered(2, playground, 11));
        world.movedTo(new Point(-1291, 518));
        world.update(new Observation.StatsChanged(2, Map.of("LEVEL", 48, "JOB", 420)));
        int[][] pepes = {{-864, 159}, {-216, 159}, {826, 39}, {286, 99}, {-369, -561}, {-856, -201}, {-618, 159}};
        for (int i = 0; i < pepes.length; i++) {
            world.update(new Observation.MonsterAppeared(3, 9001 + i, 3210450, new Point(pepes[i][0], pepes[i][1])));
        }
        ReflexPolicy policy = new ReflexPolicy(new Random(1), Disposition.FORAGER);

        Policy.Decision decision = policy.decide(mind, world, 4);

        assertEquals("get closer to the thing I can see", decision.goal());
        assertEquals(new Point(-864, 159), ((Intent.MoveTo) decision.intent()).destination());
    }

    /** Leaving a map it hunted in, it writes down how many monsters were about there. */
    @Test
    void leavingAMapNotesHowCrowdedItWas() {
        mind.take(new Observation.MapEntered(1, 10000, 0));
        ReflexPolicy policy = new ReflexPolicy(new Random(1), Disposition.FIGHTER);
        for (int i = 0; i < 12; i++) {
            world.update(new Observation.MonsterAppeared(2, 9001 + i, 100100, new Point(3000 + i, 0)));
        }
        for (int i = 0; i < 80; i++) {
            policy.decide(mind, world, 3 + i);
        }
        world.update(new Observation.MapEntered(100, 40000, 0));
        policy.decide(mind, world, 101);

        assertTrue(mind.semantic().liveBeliefs().stream().anyMatch(b -> b.subject().equals("map:10000")
                        && b.predicate().equals(agents.world.Yields.CROWDED_WITH) && b.object().equals("12")),
                "no crowd written for map:10000");
    }

    /** Thieves' Hideout's "tutorial" portal floats 46px above its floor; standing under it is at it. */
    @Test
    void standingUnderAFloatingPortalIsStandingAtIt() {
        assertTrue(ReflexPolicy.atPortal(new Point(135, -95), new Point(135, -141)));
        assertFalse(ReflexPolicy.atPortal(new Point(135, -95), new Point(135, -300)), "a floor above is not");
        assertFalse(ReflexPolicy.atPortal(new Point(60, -95), new Point(135, -141)), "nor is across the room");
    }

    /** Sleepy Dungeon II's in00 hangs halfway up the ladder at x=-216, 200px over the floor. */
    @Test
    void aPortalOnALadderIsReachedFromItsFoot() {
        int sleepyDungeonII = 105040302;
        assertTrue(ReflexPolicy.atPortal(sleepyDungeonII, new Point(-213, 2295), new Point(-213, 2095)));
        assertFalse(ReflexPolicy.atPortal(sleepyDungeonII, new Point(100, 2295), new Point(100, 2095)),
                "nothing hangs there: a floor above is still not here");
        assertFalse(ReflexPolicy.atPortal(sleepyDungeonII, new Point(-300, 2295), new Point(-213, 2095)),
                "nor is the floor beside the ladder");
    }

    /** And so the way on is taken, rather than stood under for an hour. */
    @Test
    void theWayOnUpTheLadderInSleepyDungeonIIIsTaken() {
        world.update(new Observation.MapEntered(2, 105040302, 0));
        world.movedTo(new Point(-213, 2295));
        ReflexPolicy policy = new ReflexPolicy(new Random(1), Disposition.TALKER);
        boolean tried = false;
        for (int i = 0; i < 400 && !tried; i++) {
            tried = policy.decide(mind, world, 3 + i).intent() instanceof Intent.EnterPortal door
                    && door.portalName().equals("in00");
        }
        assertTrue(tried, "in00 is entered from the foot of its ladder");
    }

    /**
     * One inherited level-1 death on map 40000, agreed by four minds, is one death - not four,
     * and not a killing ground walling off the only way out of the tutorial fields.
     */
    @Test
    void anInheritedDeathCountsOnceHoweverManyMindsAgreedOnIt() {
        mind.take(new Observation.MapEntered(1, 30000, 0));
        for (long episode = 0; episode < 4; episode++) {
            mind.semantic().assertTriple("map:40000", "killed_you_at_level", "1", episode, 0,
                    agents.memory.Belief.Provenance.HEARSAY);
        }
        mind.semantic().assertTriple("self", "level", "2", 5, 0, agents.memory.Belief.Provenance.FIRST_HAND);

        assertEquals(1, ReflexPolicy.deathsNearLevelFor(mind, 2).get("map:40000"));
    }

    @Test
    void doesNotKeepOfferingTheSameQuestEveryTick() {
        mind.take(new Observation.QuestStateChanged(2, 1031, 1));
        world.update(new Observation.NpcAppeared(3, 7001, 2100, new Point(20, 0)));
        Policy talker = new ReflexPolicy(new Random(1), Disposition.TALKER);

        assertInstanceOf(Intent.CompleteQuest.class, talker.decide(mind, world, 3).intent());

        org.junit.jupiter.api.Assertions.assertFalse(
                talker.decide(mind, world, 4).intent() instanceof Intent.CompleteQuest,
                "offering the same thing every tick is pestering, not persistence");
    }

    @Test
    void wandersWhenThereIsNothingToDo() {
        Intent intent = policy.decide(mind, world, 1).intent();

        assertInstanceOf(Intent.MoveTo.class, intent);
    }

    /**
     * The policy is the control condition, so it matters that it is not secretly clever: it
     * attacks what is near because it is near, not because it has any notion that monsters
     * are worth killing.
     */
    @Test
    void statesAGoalThatClaimsNoUnderstanding() {
        world.update(new Observation.MonsterAppeared(2, 9001, 100100, new Point(20, 0)));

        Policy.Decision decision = policy.decide(mind, world, 2);

        assertEquals("hit what is in front of me", decision.goal());
        // considered used to be the fixed list of intents the policy knows about, which told a
        // reader nothing. It now holds what else was actually on the table and what each was
        // worth, which is the thing the field was added for.
        assertFalse(decision.considered().isEmpty(), "the trace should say what else was going");
        assertTrue(decision.considered().stream().anyMatch(option -> option.contains("=")),
                "each option should carry its score: " + decision.considered());
    }

    /**
     * The starvation this exists to prevent: loot and monsters sit above NPCs, quests and
     * doors in the ladder and feed each other - killing a monster makes a drop, and a drop
     * outranks a monster - so ninety seconds of a real agent came to eighty-eight per cent
     * fighting and looting, and it never spoke to anybody.
     */
    @Test
    void looksUpFromFightingOftenEnoughToDoSomethingElse() {
        // A monster permanently within reach - the situation that starves everything else -
        // and an NPC standing there as something else worth doing. The NPC matters: an agent
        // alone in a field with one monster and nothing else should fight, and an earlier
        // version of this test demanded it "look up" into an empty room, which is fidgeting
        // rather than behaviour.
        world.update(new Observation.MonsterAppeared(2, 9001, 100100, new Point(20, 0)));
        world.update(new Observation.NpcAppeared(2, 8001, 2100, new Point(60, 0)));
        Policy grinder = new ReflexPolicy(new Random(1), Disposition.FIGHTER);

        int grinding = 0;
        int lookedUp = 0;
        for (int decision = 0; decision < Disposition.FIGHTER.attentionSpan() * 3; decision++) {
            Policy.Decision made = grinder.decide(mind, world, decision);
            if (made.intent() instanceof Intent.Attack || made.intent() instanceof Intent.PickUp) {
                grinding++;
            } else {
                lookedUp++;
            }
            // The world has to move when the agent does, or a journey can never end. Now that
            // setting off for something commits an agent to it, a test that leaves it rooted
            // to the spot measures an agent walking to an NPC it can never reach.
            if (made.intent() instanceof Intent.MoveTo going) {
                world.movedTo(going.destination());
            }
        }

        assertTrue(grinding > lookedUp, "fighting should still be what a fighter mostly does");
        assertTrue(lookedUp > 0,
                "it never did anything but fight in " + (Disposition.FIGHTER.attentionSpan() * 3)
                        + " decisions, with an NPC standing right there");
    }


    /**
     * An agent that walked in from the west should try the eastern door first.
     *
     * Choosing at random among unopened doors made each map a coin flip: one agent reached
     * Split Road of Destiny, one door from Southperry and the way off Maple Island, then
     * turned round and went back. Knowing where you came in is the only sense of direction
     * something without a map can honestly have.
     */
    @Test
    void headsOnwardRatherThanBackTheWayItCame() {
        // Positions only, no destinations known, so both doors are equally unopened.
        WorldModel.PortalTarget back = new WorldModel.PortalTarget("west00", new Point(-500, 0));
        WorldModel.PortalTarget onward = new WorldModel.PortalTarget("east00", new Point(900, 0));

        ReflexPolicy policy = new ReflexPolicy(new Random(1), Disposition.WANDERER);
        policy.cameInAt(new Point(-480, 0));

        WorldModel.PortalTarget chosen =
                policy.pickDoor(List.of(back, onward), mind, 10000, "player:1");

        assertEquals("east00", chosen.name(),
                "it walked in beside west00, so east00 is the one that leads onward");
    }

    /**
     * Every door in this room has been opened and leads somewhere the agent has been. The
     * thing it needs to remember is two maps away, and nothing in front of it says so.
     *
     * This is the stall that ran for hours: nine maps, every known exit leading back into
     * them, and one map - visited once and left by the door it came in - still holding an
     * unopened door that was the way off the island. Picking the best door in the room
     * cannot fix that, however the preferences are ranked, because the door it wants is not
     * in the room.
     */
    @Test
    void setsOffForADoorItNeverOpenedInAnotherMap() {
        mind.take(new Observation.MapEntered(1, 20000, 0));
        mind.take(new Observation.MapEntered(2, 30000, 0));
        mind.take(new Observation.MapEntered(3, 10000, 0));
        mind.infer(KnownWorld.portalRef(10000, "west00"), "leads_to",
                KnownWorld.mapRef(20000), 4);
        mind.infer(KnownWorld.portalRef(10000, "east00"), "leads_to",
                KnownWorld.mapRef(30000), 4);
        mind.saw(KnownWorld.mapRef(30000), "has_door", "north00", 4);

        ReflexPolicy policy = new ReflexPolicy(new Random(1), Disposition.WANDERER);
        // Walked in beside east00, so the sense-of-direction tie-break on its own would send
        // it west. Only the route knows better.
        policy.cameInAt(new Point(500, 0));

        WorldModel.PortalTarget chosen = policy.pickDoor(
                List.of(new WorldModel.PortalTarget("west00", new Point(-500, 0)),
                        new WorldModel.PortalTarget("east00", new Point(500, 0))),
                mind, 10000, "player:1");

        assertEquals("east00", chosen.name(),
                "the only unopened door it knows of is through east00, one map along");
    }

    /**
     * An NPC named a price. The agent could not pay it, went away, levelled up, and now can.
     *
     * The belief was already being written down and nothing read it, so the one instruction
     * that leads off Maple Island was recorded faithfully and then ignored forever.
     */
    @Test
    void goesBackToAnNpcOnceItCanPayWhatItAsked() {
        mind.take(new Observation.MapEntered(1, 20000, 0));
        mind.take(new Observation.MapEntered(2, 30000, 0));
        mind.take(new Observation.MapEntered(3, 10000, 0));
        mind.take(new Observation.StatsChanged(4, Map.of("LEVEL", 12, "MESO", 900)));
        mind.hear("npc:22000", "wants_first", "be level 6 and bring 150 mesos", 5);
        mind.infer("npc:22000", "present_in", KnownWorld.mapRef(20000), 5);
        mind.infer(KnownWorld.portalRef(10000, "west00"), "leads_to",
                KnownWorld.mapRef(20000), 5);
        mind.infer(KnownWorld.portalRef(10000, "east00"), "leads_to",
                KnownWorld.mapRef(30000), 5);
        mind.saw(KnownWorld.mapRef(30000), "has_door", "north00", 5);

        world.update(new Observation.MapEntered(6, 10000, 0));
        world.update(new Observation.StatsChanged(6, Map.of("LEVEL", 12)));

        ReflexPolicy policy = new ReflexPolicy(new Random(1), Disposition.WANDERER);
        policy.decide(mind, world, 6);          // notices what it is owed
        // Walked in beside west00, so both the direction tie-break and the unopened door it
        // knows of point east. Only the errand points back the other way.
        policy.cameInAt(new Point(-500, 0));

        WorldModel.PortalTarget chosen = policy.pickDoor(
                List.of(new WorldModel.PortalTarget("west00", new Point(-500, 0)),
                        new WorldModel.PortalTarget("east00", new Point(500, 0))),
                mind, 10000, "player:1");

        assertEquals("west00", chosen.name(),
                "the errand is west; the unopened door east is the more interesting trip "
                        + "and it should still lose to a conversation it can now afford");
    }

    @Test
    void willNotSetOffForAnNpcItStillCannotAfford() {
        mind.take(new Observation.MapEntered(1, 20000, 0));
        mind.take(new Observation.MapEntered(2, 10000, 0));
        mind.hear("npc:22000", "wants_first", "come back at level 30", 3);
        mind.infer("npc:22000", "present_in", KnownWorld.mapRef(20000), 3);

        world.update(new Observation.StatsChanged(4, Map.of("LEVEL", 12)));

        ReflexPolicy policy = new ReflexPolicy(new Random(1), Disposition.WANDERER);
        policy.decide(mind, world, 4);

        assertFalse(policy.decide(mind, world, 5).goal().contains("errand"),
                "level 12 is not level 30, so there is nothing to go back for yet");
    }

    @Test
    void readsAPriceOutOfWhateverTheNpcActuallySaid() {
        assertTrue(ReflexPolicy.canPay("you must be level 6 and have 150 mesos", 10, 200));
        assertFalse(ReflexPolicy.canPay("you must be level 6 and have 150 mesos", 3, 200));
        assertFalse(ReflexPolicy.canPay("you must be level 6 and have 150 mesos", 10, 20));
        assertTrue(ReflexPolicy.canPay("1,500 mesos", 1, 2000));
        assertFalse(ReflexPolicy.canPay("1,500 mesos", 1, 900));
    }

    /**
     * Silence used to be taken for consent: an unreadable condition sent the agent back to
     * ask. With a cooldown between asks that became a round trip every few minutes, for ever -
     * Agent1 went back to Southperry thirteen times in an hour for conditions like "class
     * selection options". Only something it can count is something it can meet.
     */
    @Test
    void doesNotGoBackForAConditionItCannotCheck() {
        assertFalse(ReflexPolicy.canPay("prove yourself worthy first", 1, 0));
        assertFalse(ReflexPolicy.canPay("No specific requirement stated", 30, 99999));
        assertTrue(ReflexPolicy.canPay("be level 6", 6, 0));
    }

    /**
     * Two agents wiped clean landed in Lith Harbor, recorded all twenty-eight of its exits,
     * tried none of them, and spent fifteen minutes walking at one NPC standing on a ledge
     * they cannot climb to. Hundreds of MoveTo to the same point, the commitment bonus
     * winning the argument every time, and no mechanism anywhere for changing its mind.
     */
    @Test
    void givesUpOnSomewhereItCannotGetTo() {
        Point unreachable = new Point(2000, 0);
        world.update(new Observation.NpcAppeared(2, 7001, 2100, unreachable));
        Policy policy = new ReflexPolicy(new Random(1), Disposition.TALKER);

        boolean stillWalkingAtIt = false;
        for (int decision = 0; decision < 60; decision++) {
            Intent intent = policy.decide(mind, world, decision).intent();
            world.movedTo(new Point(0, 0));     // every step leaves it exactly where it was
            if (decision >= 45) {
                stillWalkingAtIt |= intent instanceof Intent.MoveTo going
                        && going.destination().equals(unreachable);
            }
        }

        assertFalse(stillWalkingAtIt,
                "after fifteen decisions that got it no closer it should have given up");
    }

    /**
     * An NPC that moves you must not get a door blamed for it.
     *
     * NPC 2007 stands a few steps from where every new character appears and asks "would you
     * like to skip the tutorials and head straight to Lith Harbor?". An agent said yes,
     * crossed an ocean, and credited the journey to portal glBmsg1 - which the map data
     * gives no destination and no script, and which cannot move anybody anywhere. The belief
     * graph gained a road that was never there, and routing plans along those.
     */
    @Test
    void willNotBlameADoorForAJourneyAnNpcGaveIt() {
        ReflexPolicy policy = new ReflexPolicy(new Random(1), Disposition.WANDERER);
        for (int decision = 0; decision < 400 && policy.doorsAwaitingVerdict() == 0; decision++) {
            Intent intent = policy.decide(mind, world, decision).intent();
            if (intent instanceof Intent.MoveTo going) {
                world.movedTo(going.destination());     // let it actually get there
            }
        }
        assertTrue(policy.doorsAwaitingVerdict() > 0,
                "it walked into a door, so it should be waiting to see what that did");

        // Someone turns up and it says hello. Whatever moves the agent after this, the door
        // it touched a moment ago is no longer the obvious culprit.
        world.update(new Observation.NpcAppeared(50, 7001, 2100, world.selfPosition()));
        for (int decision = 400; decision < 800 && policy.doorsAwaitingVerdict() > 0; decision++) {
            Intent intent = policy.decide(mind, world, decision).intent();
            if (intent instanceof Intent.MoveTo going) {
                world.movedTo(going.destination());
            }
        }

        assertEquals(0, policy.doorsAwaitingVerdict(),
                "talking to someone who could move you voids the door's pending verdict");
    }

    /** The other half: a journey that is working must not be called off for being long. */
    @Test
    void keepsGoingWhileItIsStillGettingCloser() {
        Point acrossTheMap = new Point(3000, 0);
        world.update(new Observation.NpcAppeared(2, 7001, 2100, acrossTheMap));
        Policy policy = new ReflexPolicy(new Random(1), Disposition.TALKER);

        Intent intent = null;
        Point walked = new Point(0, 0);
        for (int decision = 0; decision < 30; decision++) {
            intent = policy.decide(mind, world, decision).intent();
            walked = new Point(walked.x + 75, 0);   // one honest walking step
            world.movedTo(walked);
        }

        assertEquals(acrossTheMap,
                assertInstanceOf(Intent.MoveTo.class, intent).destination(),
                "it was getting closer every decision; there was nothing wrong with it");
    }

    /**
     * A shop is a room, not a place: one way out, one shopkeeper, nothing to find.
     *
     * Generation one shuttled between Lith Harbor and four of its shop interiors for hours;
     * generation two did the same between Southperry and its armoury. The waste is what
     * happens *after* the shopkeeper has been dealt with - talking goes quiet for a while,
     * and with nothing else in the room the agent falls back to wandering the furniture.
     * Indoors it should take the door instead, because the door is the only other thing
     * there is.
     */
    @Test
    void leavesAShopOnceItHasDealtWithTheShopkeeper() {
        WorldModel shop = new WorldModel();
        shop.update(new Observation.MapEntered(1, 1000001, 0));
        shop.movedTo(new Point(0, 0));
        shop.update(new Observation.NpcAppeared(2, 7001, 2100, new Point(20, 0)));
        assertEquals(1, shop.portals().size(),
                "a shop interior has exactly one usable portal, which is what makes it a room");

        ReflexPolicy wanderer = new ReflexPolicy(new Random(1), Disposition.WANDERER);
        int wandered = 0;
        int headedOut = 0;
        for (int decision = 0; decision < 120; decision++) {
            Policy.Decision made = wanderer.decide(mind, shop, decision);
            if (made.goal().startsWith("wander")) {
                wandered++;
            }
            if (made.goal().contains("way out") || made.intent() instanceof Intent.EnterPortal) {
                headedOut++;
            }
            if (made.intent() instanceof Intent.MoveTo going) {
                shop.movedTo(going.destination());
            }
        }

        assertTrue(headedOut > wandered,
                "in a room with one door it should be leaving, not milling about: "
                        + headedOut + " towards the door against " + wandered + " wandering");
    }

    /**
     * Two doors, both leading somewhere it has been. One goes back into a shop it has
     * already seen all of; the other goes to a town with more to it. The shop teaches it
     * nothing, and it went in and out of one for hours before this.
     */
    @Test
    void willNotStepBackIntoAShopItHasAlreadySeenAllOf() {
        mind.take(new Observation.MapEntered(1, 1000001, 0));   // the shop
        mind.take(new Observation.MapEntered(2, 50000, 0));     // and a town
        mind.take(new Observation.MapEntered(3, 10000, 0));     // now standing here
        mind.saw(KnownWorld.mapRef(1000001), "has_door", "out00", 4);
        mind.infer(KnownWorld.portalRef(1000001, "out00"), "leads_to",
                KnownWorld.mapRef(10000), 4);
        mind.saw(KnownWorld.mapRef(50000), "has_door", "east00", 4);
        mind.saw(KnownWorld.mapRef(50000), "has_door", "west00", 4);
        mind.infer(KnownWorld.portalRef(50000, "east00"), "leads_to",
                KnownWorld.mapRef(10000), 4);
        mind.infer(KnownWorld.portalRef(50000, "west00"), "leads_to",
                KnownWorld.mapRef(10000), 4);
        // Nothing unopened anywhere it knows of, so the frontier router finds no route and
        // the fallback rank is what actually decides. Without that the routing answers
        // first and this test proves nothing.
        mind.saw(KnownWorld.mapRef(10000), "has_door", "in00", 4);
        mind.saw(KnownWorld.mapRef(10000), "has_door", "east00", 4);
        // From here: in00 goes into the spent shop, east00 goes to the town.
        mind.infer(KnownWorld.portalRef(10000, "in00"), "leads_to",
                KnownWorld.mapRef(1000001), 4);
        mind.infer(KnownWorld.portalRef(10000, "east00"), "leads_to",
                KnownWorld.mapRef(50000), 4);

        ReflexPolicy policy = new ReflexPolicy(new Random(1), Disposition.WANDERER);
        // Walked in at the origin, so the shop door is the far one - which is the door the
        // "head onward rather than back" tie-break would pick on its own. Only knowing the
        // shop is spent overrides that.
        policy.cameInAt(new Point(0, 0));

        WorldModel.PortalTarget chosen = policy.pickDoor(
                List.of(new WorldModel.PortalTarget("in00", new Point(-600, 0)),
                        new WorldModel.PortalTarget("east00", new Point(40, 0))),
                mind, 10000, "player:1");

        assertEquals("east00", chosen.name(),
                "the shop has one door and it has already used it; there is nothing in there");
    }

    /**
     * Nothing left to explore, so go where you remember something living.
     *
     * Two agents inherited a map of a hundred and three places and had nowhere to go: their
     * island was fully opened by the generation before them, and the rest of that map was
     * reached by an NPC warp, which leaves no edge to walk along. Every door fell through to
     * the weakest rule available, which walked them between shops and tutorial rooms for
     * half an hour - none of which hold monsters - and a fighter did no fighting and gained
     * no levels. It was carrying three hundred sightings of monsters the whole time.
     */
    @Test
    void whenThereIsNothingLeftToOpenItGoesHunting() {
        for (int map : new int[]{10000, 40000, 50000, 60000}) {
            mind.take(new Observation.MapEntered(1, map, 0));
        }
        // Every door everywhere is opened, so there is no frontier to route to.
        record Door(int from, String name, int to) { }
        List<Door> world = List.of(
                new Door(10000, "west00", 40000), new Door(10000, "east00", 50000),
                new Door(40000, "out00", 10000), new Door(40000, "in00", 10000),
                new Door(50000, "west00", 10000), new Door(50000, "east00", 60000),
                new Door(60000, "out00", 50000), new Door(60000, "in00", 50000));
        for (Door door : world) {
            mind.saw(KnownWorld.mapRef(door.from()), "has_door", door.name(), 4);
            mind.infer(KnownWorld.portalRef(door.from(), door.name()), "leads_to",
                    KnownWorld.mapRef(door.to()), 4);
        }
        // The only thing it remembers living is two maps east.
        mind.infer("monster:100100", "present_in", KnownWorld.mapRef(60000), 4);

        ReflexPolicy policy = new ReflexPolicy(new Random(1), Disposition.FIGHTER);
        // Walked in at the origin, so west00 is the far door - the one the "head onward"
        // tie-break takes on its own. Only remembering the monsters points east.
        policy.cameInAt(new Point(0, 0));

        WorldModel.PortalTarget chosen = policy.pickDoor(
                List.of(new WorldModel.PortalTarget("west00", new Point(-600, 0)),
                        new WorldModel.PortalTarget("east00", new Point(40, 0))),
                mind, 10000, "player:1");

        assertEquals("east00", chosen.name(),
                "nothing left to open, so the remembered hunting ground is the reason to move");
    }

    /**
     * The one it has not met, not the one it is standing next to.
     *
     * Both agents spent half an hour in Southperry among people they had already spoken to,
     * while Shanks - who sells the only passage off Maple Island - stood two platforms above
     * them. They perceived him fourteen times and never once approached: the talk choice
     * only ever considered the nearest NPC, and one agent's highest point in the map was
     * y=140, which is exactly the height of the NPC it had already talked to.
     */
    @Test
    void crossesTheMapForSomebodyItHasNeverSpokenTo() {
        // The near one has no quest to give - one that has is worth asking before walking off.
        world.update(new Observation.NpcAppeared(2, 7001, 12345, new Point(20, 0)));
        world.update(new Observation.NpcAppeared(3, 7002, 22000, new Point(900, -400)));
        // It has already heard what the near one has to say, first-hand.
        mind.take(new Observation.DialogueShown(4, 12345, "hello again", 0));

        Policy talker = new ReflexPolicy(new Random(1), Disposition.TALKER);
        Intent intent = talker.decide(mind, world, 5).intent();

        Point heading = assertInstanceOf(Intent.MoveTo.class, intent).destination();
        assertEquals(new Point(900, -400), heading,
                "the stranger is nine hundred pixels away and worth the walk; the one "
                        + "underfoot has already been heard");
    }

    /** With nobody new about, the nearest is still the sensible one to bother. */
    @Test
    void otherwiseItTalksToWhoeverIsNearest() {
        world.update(new Observation.NpcAppeared(2, 7001, 2100, new Point(20, 0)));
        world.update(new Observation.NpcAppeared(3, 7002, 22000, new Point(900, -400)));

        Policy talker = new ReflexPolicy(new Random(1), Disposition.TALKER);
        Intent intent = talker.decide(mind, world, 4).intent();

        assertTrue(intent instanceof Intent.TalkTo || intent instanceof Intent.StartQuest,
                "neither has been met, so the one underfoot wins and gets talked to, got "
                        + intent.getClass().getSimpleName());
    }

    /**
     * One NPC that will not answer must not cost the agent the whole decision.
     *
     * Some NPCs never open a dialogue - the server logs "NPC 21000 is not coded" - so no
     * conversation is ever recorded and they stay strangers forever. An agent in Southperry
     * picked the nearest such stranger, got nothing, was barred from asking it again for six
     * hundred decisions, and offered no talk option at all in the meantime. Shanks stood
     * three platforms up, the only reason to be in that map, and was never considered
     * because the selection had already been spent on somebody who would not speak.
     */
    @Test
    void looksPastAnNpcItHasJustAskedAndGotNothingFrom() {
        Point nearAndSilent = new Point(20, 0);
        Point fartherAndWorthIt = new Point(900, -400);
        world.update(new Observation.NpcAppeared(2, 7001, 21000, nearAndSilent));
        world.update(new Observation.NpcAppeared(3, 7002, 22000, fartherAndWorthIt));

        ReflexPolicy policy = new ReflexPolicy(new Random(1), Disposition.TALKER);

        // It tries the near one first - nothing is known about either yet.
        Intent first = policy.decide(mind, world, 0).intent();
        assertTrue(first instanceof Intent.TalkTo || first instanceof Intent.MoveTo,
                "it should engage the nearest of two strangers, got "
                        + first.getClass().getSimpleName());

        // That one never answers, so no conversation is recorded. It should now look past it
        // rather than spend every decision on somebody who will not speak.
        boolean reachedForTheOtherOne = false;
        for (int decision = 1; decision < 40 && !reachedForTheOtherOne; decision++) {
            Intent intent = policy.decide(mind, world, decision).intent();
            reachedForTheOtherOne = intent instanceof Intent.MoveTo going
                    && going.destination().equals(fartherAndWorthIt);
        }

        assertTrue(reachedForTheOtherOne,
                "the silent one is asked and set aside; the other is still worth crossing to");
    }

    /**
     * Hear somebody out before taking what they are handing you.
     *
     * Shanks offers quest 1028, so an agent standing in front of him took the quest every
     * single time and never opened a conversation - and "do you want to go to Victoria
     * Island? It costs 150 mesos" only exists inside the conversation. The model could read
     * that line correctly in isolation and was never once shown it.
     */
    @Test
    void listensToSomebodyBeforeTakingTheirQuest() {
        // 2100 starts quest 1031 and this agent has never heard it speak.
        world.update(new Observation.NpcAppeared(2, 7001, 2100, new Point(20, 0)));

        Policy talker = new ReflexPolicy(new Random(1), Disposition.TALKER);
        Intent first = talker.decide(mind, world, 2).intent();

        assertInstanceOf(Intent.TalkTo.class, first,
                "it has a quest to give, but nobody has heard what else it has to say");
    }

    /** Once heard, the quest is the useful thing about them. */
    @Test
    void takesTheQuestOnceItHasHeardThemSpeak() {
        world.update(new Observation.NpcAppeared(2, 7001, 2100, new Point(20, 0)));
        mind.take(new Observation.DialogueShown(3, 2100, "good day to you", 0));

        Policy talker = new ReflexPolicy(new Random(1), Disposition.TALKER);
        Intent then = talker.decide(mind, world, 4).intent();

        assertInstanceOf(Intent.StartQuest.class, then,
                "the conversation has been had; now the quest is what is left");
    }

    /**
     * One hello is enough to have asked. Some NPCs never answer - the server calls them
     * "not coded" - so no conversation is ever recorded, and an agent that waits for one
     * before taking their quest waits for ever. One said hello three hundred and eighty-five
     * times in half an hour and did nothing else at all.
     */
    @Test
    void takesTheQuestAfterOneUnansweredHello() {
        world.update(new Observation.NpcAppeared(2, 7001, 2100, new Point(20, 0)));
        Policy talker = new ReflexPolicy(new Random(1), Disposition.TALKER);

        assertInstanceOf(Intent.TalkTo.class, talker.decide(mind, world, 2).intent(),
                "first it says hello, because nobody has heard this one speak");

        // No dialogue comes back - this one never answers anybody.
        Intent next = null;
        for (int decision = 3; decision < 12; decision++) {
            next = talker.decide(mind, world, decision).intent();
            if (next instanceof Intent.StartQuest) {
                break;
            }
        }

        assertInstanceOf(Intent.StartQuest.class, next,
                "having asked once and got nothing, it should take the quest and move on");
    }

    /**
     * A quest used to exempt an agent from ever feeling stuck, and a quest nobody was going to
     * finish held a fighter in one field for hours. Now it buys patience, and runs out.
     */
    @Test
    void aQuestDelaysFeelingStuckButDoesNotPreventIt() {
        mind.take(new Observation.MapEntered(1, 10000, 0));
        mind.saw("quest:1031", "state", "1", 1);
        ReflexPolicy reflexes = new ReflexPolicy(new Random(1), Disposition.FIGHTER);
        int patience = Disposition.FIGHTER.patience();

        for (int decision = 0; decision <= patience + 1; decision++) {
            reflexes.decide(mind, world, decision);
        }
        assertFalse(reflexes.isStale(), "one stretch of patience is not enough while a quest is open");

        for (int decision = patience + 2; decision <= 3 * patience + 2; decision++) {
            reflexes.decide(mind, world, decision);
        }
        assertTrue(reflexes.isStale(), "three stretches with nothing found is stuck, quest or not");
    }

    /** Finding something out is what resets it - not a level, not a change of map. */
    @Test
    void findingSomethingOutIsProgress() {
        mind.take(new Observation.MapEntered(1, 10000, 0));
        ReflexPolicy reflexes = new ReflexPolicy(new Random(1), Disposition.FIGHTER);
        for (int decision = 0; decision < 50; decision++) {
            reflexes.decide(mind, world, decision);
        }
        assertTrue(reflexes.decisionsSinceProgress() > 40, "" + reflexes.decisionsSinceProgress());

        mind.saw("npc:2005", "present_in", "map:10000", 60);
        reflexes.decide(mind, world, 61);

        assertEquals(0, reflexes.decisionsSinceProgress());
    }

    /**
     * Somebody who has stranded this agent is not somebody to go back to. Declining the offer
     * alone left it walking up to them, hearing it again, and saying no, on repeat.
     */
    @Test
    void doesNotGoBackToSomebodyWhoStrandedIt() {
        mind.take(new Observation.MapEntered(1, 10000, 0));
        world.update(new Observation.NpcAppeared(2, 700, 10203, new Point(30, 0)));
        mind.infer("npc:10203", "strands_you", "true", 2);
        ReflexPolicy wanderer = new ReflexPolicy(new Random(1), Disposition.WANDERER);

        for (int decision = 3; decision < 40; decision++) {
            Intent intent = wanderer.decide(mind, world, decision).intent();
            assertFalse(intent instanceof Intent.TalkTo talk && talk.npcId() == 10203,
                    "walked back up to the one that stranded it at decision " + decision);
            assertFalse(intent instanceof Intent.StartQuest quest && quest.npcId() == 10203);
        }
    }

    /**
     * Agent0's loop, from the trace: in Southperry the errand rule sent it to Split Road;
     * there, with the errand in the room, the stranger rule sent it back; in Southperry, with
     * the stranger in the room, the errand rule sent it again. Four hundred door decisions in
     * five minutes. Having just been somewhere for a reason is now part of what it is worth.
     */
    @Test
    void doesNotHeadStraightBackToWhereItJustWentFor() {
        int southperry = 2000000;
        int splitRoad = 1020000;
        mind.take(new Observation.MapEntered(1, splitRoad, 0));
        mind.take(new Observation.MapEntered(2, southperry, 0));
        mind.saw(KnownWorld.mapRef(southperry), "has_door", "west00", 3);
        mind.saw(KnownWorld.mapRef(splitRoad), "has_door", "east00", 3);
        mind.infer(KnownWorld.portalRef(southperry, "west00"), "leads_to", KnownWorld.mapRef(splitRoad), 3);
        mind.infer(KnownWorld.portalRef(splitRoad, "east00"), "leads_to", KnownWorld.mapRef(southperry), 3);
        // Somebody waiting in Split Road whose price it can pay, and a stranger in Southperry.
        mind.take(new Observation.StatsChanged(4, Map.of("LEVEL", 12, "MESO", 900)));
        mind.hear("npc:10200", "wants_first", "be level 10", 4);
        mind.infer("npc:10200", "present_in", KnownWorld.mapRef(splitRoad), 4);
        mind.infer("npc:2101", "present_in", KnownWorld.mapRef(southperry), 4);
        List<WorldModel.PortalTarget> southperryDoors =
                List.of(new WorldModel.PortalTarget("west00", new Point(-500, 0)));
        List<WorldModel.PortalTarget> splitRoadDoors =
                List.of(new WorldModel.PortalTarget("east00", new Point(500, 0)));

        ReflexPolicy policy = new ReflexPolicy(new Random(1), Disposition.WANDERER);
        world.update(new Observation.MapEntered(5, southperry, 0));
        world.update(new Observation.StatsChanged(5, Map.of("LEVEL", 12)));
        policy.decide(mind, world, 5);
        assertEquals("west00", policy.pickDoor(southperryDoors, mind, southperry, "player:1").name());
        assertEquals(Optional.of(KnownWorld.mapRef(splitRoad)), policy.destination());

        // It gets there. Whatever it did about the errand, it went for it.
        world.update(new Observation.MapEntered(6, splitRoad, 0));
        mind.take(new Observation.MapEntered(6, splitRoad, 0));
        policy.decide(mind, world, 6);
        assertEquals(Optional.empty(), policy.destination(), "arrived, so nowhere to be heading");
        assertEquals("east00", policy.pickDoor(splitRoadDoors, mind, splitRoad, "player:1").name(),
                "the stranger in Southperry is a reason to go back");

        // And back in Southperry, Split Road is somewhere it has just been for that errand.
        world.update(new Observation.MapEntered(7, southperry, 0));
        mind.take(new Observation.MapEntered(7, southperry, 0));
        policy.decide(mind, world, 7);
        policy.pickDoor(southperryDoors, mind, southperry, "player:1");
        assertFalse(policy.destination().filter(KnownWorld.mapRef(splitRoad)::equals).isPresent(),
                "heading straight back to where it has just been for the same errand");
    }

    /**
     * The model looked at every place the agent knows the way to and picked one. An unopened
     * door in this room would ordinarily come first; it is still there on the way back.
     */
    @Test
    void goesWhereTheModelChoseEvenPastAnUnopenedDoor() {
        mind.take(new Observation.MapEntered(1, 20000, 0));
        mind.take(new Observation.MapEntered(2, 10000, 0));
        mind.infer(KnownWorld.portalRef(10000, "west00"), "leads_to", KnownWorld.mapRef(20000), 3);
        ReflexPolicy policy = new ReflexPolicy(new Random(1), Disposition.WANDERER);
        List<WorldModel.PortalTarget> doors = List.of(
                new WorldModel.PortalTarget("west00", new Point(-500, 0)),
                new WorldModel.PortalTarget("east00", new Point(500, 0)));   // never opened

        assertEquals("east00", policy.pickDoor(doors, mind, 10000, "player:1").name(),
                "left to itself, the unopened door comes first");

        policy.headFor(KnownWorld.mapRef(20000), "somebody you have never spoken to");

        assertEquals("west00", policy.pickDoor(doors, mind, 10000, "player:1").name());
    }

    /**
     * Some NPCs have no script and never open a dialogue. They stayed strangers for ever - a
     * reason to travel to their map and to say hello on arrival - and one agent greeted three
     * of them eighty-three times between them without a word back.
     */
    @Test
    void learnsWhoNeverAnswersAndStopsGreetingThem() {
        mind.take(new Observation.MapEntered(1, 10000, 0));
        world.update(new Observation.NpcAppeared(2, 700, 12100, new Point(30, 0)));
        ReflexPolicy talker = new ReflexPolicy(new Random(1), Disposition.TALKER);

        int greetings = 0;
        int lastGreeting = -1;
        for (int decision = 3; decision < 1400; decision++) {
            Intent intent = talker.decide(mind, world, decision).intent();
            if (intent instanceof Intent.TalkTo talk && talk.npcId() == 12100) {
                greetings++;
                lastGreeting = decision;
            }
        }

        assertTrue(mind.semantic().liveBeliefs().stream()
                        .anyMatch(b -> b.subject().equals("npc:12100")
                                && b.predicate().equals("does_not_answer")
                                && b.provenance() == agents.memory.Belief.Provenance.FIRST_HAND),
                "greeted " + greetings + " times and never heard back, and did not notice");
        assertTrue(greetings <= 2, "kept greeting somebody who never answers: " + greetings);
        assertTrue(lastGreeting < 1400 - 600, "still greeting them at decision " + lastGreeting);
    }

    /** Somebody who has spoken once is not written off for one missed hello. */
    @Test
    void somebodyWhoHasAnsweredIsNeverCalledSilent() {
        mind.take(new Observation.MapEntered(1, 10000, 0));
        mind.take(new Observation.DialogueShown(2, 2100, "Welcome!", 0));
        world.update(new Observation.NpcAppeared(2, 700, 2100, new Point(30, 0)));
        ReflexPolicy talker = new ReflexPolicy(new Random(1), Disposition.TALKER);

        for (int decision = 3; decision < 1400; decision++) {
            talker.decide(mind, world, decision);
        }

        assertFalse(mind.semantic().liveBeliefs().stream()
                .anyMatch(b -> b.predicate().equals("does_not_answer")));
    }

    /**
     * Nothing to do, so it wanders - and wandering is walking somewhere, not pacing. A new
     * random point either side on every decision made an idle agent reverse direction on
     * nearly every step.
     */
    @Test
    void wandersSomewhereRatherThanPacingOnTheSpot() {
        WorldModel southperry = new WorldModel();
        southperry.update(new Observation.MapEntered(1, 2000000, 0));
        southperry.movedTo(new Point(300, 527));
        mind.take(new Observation.MapEntered(1, 2000000, 0));
        ReflexPolicy fighter = new ReflexPolicy(new Random(1), Disposition.FIGHTER);
        IntentExecutor legs = new IntentExecutor(packet -> { });

        int reversals = 0;
        int lastDirection = 0;
        for (int decision = 2; decision < 80; decision++) {
            Point before = southperry.selfPosition();
            Policy.Decision chosen = fighter.decide(mind, southperry, decision);
            if (chosen.goal().equals("wander")) {
                legs.execute(chosen.intent(), southperry);
            }
            int dx = southperry.selfPosition().x - before.x;
            if (dx != 0) {
                int direction = Integer.signum(dx);
                if (lastDirection != 0 && direction != lastDirection) {
                    reversals++;
                }
                lastDirection = direction;
            }
        }

        assertTrue(reversals <= 6, "turned round " + reversals + " times in 78 decisions of wandering");
    }

    /**
     * A Hill West of Henesys, from a ledge at y=-115. The agent once set off for a door it could
     * not reach, got nowhere, gave up, chose it again, and paced the ledge. Only a door it can
     * reach is a door to choose. (The high door, in00, is reached now - by a chain of three
     * ropes - so it is no longer the example; the rule is.)
     */
    @Test
    void choosesADoorItCanActuallyGetTo() {
        int hill = 104030000;
        WorldModel ledge = new WorldModel();
        ledge.update(new Observation.MapEntered(1, hill, 0));
        ledge.movedTo(new Point(-2300, -115));
        mind.take(new Observation.MapEntered(1, hill, 0));
        ReflexPolicy wanderer = new ReflexPolicy(new Random(1), Disposition.WANDERER);

        java.util.Set<String> headedFor = new java.util.HashSet<>();
        for (int decision = 2; decision < 400; decision++) {
            Policy.Decision d = wanderer.decide(mind, ledge, decision);
            if (d.goal().startsWith("walk to a way out: ")) {
                headedFor.add(d.goal().substring("walk to a way out: ".length()).split(" ")[0]);
            }
        }

        assertFalse(headedFor.isEmpty(), "never set off for a door at all");
        java.util.Set<String> reachable = agents.world.Doorways.from(hill, new Point(-2300, -115));
        assertTrue(reachable.containsAll(headedFor),
                "set off for a door it cannot reach: " + headedFor + ", reachable " + reachable);
    }

    private void fullBagNextToAShopkeeper(int x) {
        mind.take(new Observation.ShopOpened(2, 1012000, List.of()));
        world.update(new Observation.InventoryShown(2, 100, Map.of(1, 24, 2, 24, 3, 24, 4, 1, 5, 24),
                List.of(new agents.percept.Item(4, 1, 4000019, 1, null))));
        world.update(new Observation.NpcAppeared(3, 7001, 1012000, new Point(x, 0)));
    }

    /** With a full bag, somebody who has opened a shop before is worth the walk. */
    @Test
    void goesToSellWhenTheBagIsFull() {
        fullBagNextToAShopkeeper(20);

        Intent intent = policy.decide(mind, world, 4).intent();

        assertEquals(1012000, assertInstanceOf(Intent.TalkTo.class, intent).npcId());
    }

    @Test
    void walksOverToAShopkeeperOutOfReach() {
        fullBagNextToAShopkeeper(300);

        Intent intent = policy.decide(mind, world, 4).intent();

        assertEquals(new Point(300, 0), assertInstanceOf(Intent.MoveTo.class, intent).destination());
    }

    @Test
    void hasNoBusinessWithAShopWithRoomInTheBag() {
        mind.take(new Observation.ShopOpened(2, 1012000, List.of()));
        world.update(new Observation.InventoryShown(2, 0, Map.of(1, 24, 2, 24, 3, 24, 4, 24, 5, 24), List.of()));

        assertFalse(ReflexPolicy.needsAShop(world, mind, 4));
    }

    /**
     * A full bag of nothing a shop would take is no business with one: a Thief rode the
     * Danger Zone Taxi 161 times in a day between two shops, selling nothing at either.
     */
    @Test
    void hasNoBusinessWithAShopWhenNothingInTheFullBagIsSpare() {
        mind.take(new Observation.ShopOpened(2, 1012000, List.of()));
        world.update(new Observation.InventoryShown(2, 0, Map.of(1, 24, 2, 24, 3, 24, 4, 1, 5, 24),
                List.of(new agents.percept.Item(4, 1, 4031012, 1, null))));
        world.update(new Observation.NpcAppeared(3, 7001, 1012000, new Point(20, 0)));

        assertFalse(ReflexPolicy.needsAShop(world, mind, 4));
        String goal = policy.decide(mind, world, 4).goal();
        assertFalse(goal.contains("sell"), goal);
    }

    /** Knowing what heals and carrying none of it, with money, is business too. */
    @Test
    void goesShoppingWhenOutOfWhatHeals() {
        mind.take(new Observation.ShopOpened(2, 1012000, List.of(
                new Observation.ShopOpened.ShopItem(0, 2000000, 50))));
        mind.infer("item:2000000", "restores_hp", "true", 2);
        world.update(new Observation.InventoryShown(2, 300, Map.of(1, 24, 2, 24, 3, 24, 4, 24, 5, 24), List.of()));
        world.update(new Observation.NpcAppeared(3, 7001, 1012000, new Point(20, 0)));

        assertTrue(ReflexPolicy.needsAShop(world, mind, 4));
        assertEquals(1012000, assertInstanceOf(Intent.TalkTo.class, policy.decide(mind, world, 4).intent()).npcId());
    }

    /**
     * The loop this was written for: an agent out of potions walked to the pet-food seller
     * forty times an hour, because it ran a shop, for potions it had never stocked.
     */
    @Test
    void doesNotGoForPotionsToAShopThatHasNeverStockedThem() {
        mind.take(new Observation.ShopOpened(2, 1012004, List.of(
                new Observation.ShopOpened.ShopItem(0, 2120000, 30))));
        mind.infer("item:2000000", "restores_hp", "true", 2);
        world.update(new Observation.InventoryShown(2, 300, Map.of(1, 24, 2, 24, 3, 24, 4, 24, 5, 24), List.of()));
        world.update(new Observation.NpcAppeared(3, 7001, 1012004, new Point(20, 0)));

        assertFalse(ReflexPolicy.needsAShop(world, mind, 4));
        assertFalse(policy.decide(mind, world, 4).goal().contains("heals"));
    }

    /** With a full bag any shop will do: they all buy. */
    @Test
    void sellsToAnyShopWhenTheBagIsFull() {
        mind.take(new Observation.ShopOpened(2, 1012004, List.of(
                new Observation.ShopOpened.ShopItem(0, 2120000, 30))));
        world.update(new Observation.InventoryShown(2, 100, Map.of(1, 24, 2, 24, 3, 24, 4, 1, 5, 24),
                List.of(new agents.percept.Item(4, 1, 4000019, 1, null))));
        world.update(new Observation.NpcAppeared(3, 7001, 1012004, new Point(20, 0)));

        assertEquals(1012004, assertInstanceOf(Intent.TalkTo.class, policy.decide(mind, world, 4).intent()).npcId());
    }

    /** A line from 10000: west00 to 20000, east00 to 30000 with a door never opened beyond. */
    private void aJunction() {
        mind.take(new Observation.MapEntered(1, 20000, 0));
        mind.take(new Observation.MapEntered(2, 30000, 0));
        mind.take(new Observation.MapEntered(3, 10000, 0));
        mind.infer(KnownWorld.portalRef(10000, "west00"), "leads_to", KnownWorld.mapRef(20000), 4);
        mind.infer(KnownWorld.portalRef(10000, "east00"), "leads_to", KnownWorld.mapRef(30000), 4);
        mind.saw(KnownWorld.mapRef(30000), "has_door", "north00", 4);
    }

    private static final List<WorldModel.PortalTarget> JUNCTION_DOORS = List.of(
            new WorldModel.PortalTarget("west00", new Point(-500, 0)),
            new WorldModel.PortalTarget("east00", new Point(500, 0)));

    /** "Get this letter to #p1072000# who's around #m102020300#": being sent is a reason to go. */
    @Test
    void goesWhereItWasSent() {
        aJunction();
        mind.hear("npc:1022000", "sends_you_to", "map:20000", 5);
        world.update(new Observation.MapEntered(6, 10000, 0));
        ReflexPolicy policy = new ReflexPolicy(new Random(1), Disposition.WANDERER);
        policy.decide(mind, world, 6);
        policy.cameInAt(new Point(-500, 0));

        assertEquals("west00", policy.pickDoor(JUNCTION_DOORS, mind, 10000, "player:1").name(),
                "the unopened door east is the better trip, and it should lose to being sent west");
    }

    private void aBanditAt(int level) {
        world.update(new Observation.MapEntered(10, 10000, 0));
        world.update(new Observation.StatsChanged(10, Map.of("LEVEL", level, "JOB", 420)));
    }

    /** At 70 in a second job, its chief is where it goes, without anybody saying so. */
    @Test
    void goesToItsChiefAtSeventyInASecondJob() {
        aJunction();
        mind.saw("npc:2020011", "present_in", "map:20000", 4);
        aBanditAt(70);
        ReflexPolicy policy = new ReflexPolicy(new Random(1), Disposition.WANDERER);
        policy.decide(mind, world, 10);
        policy.cameInAt(new Point(-500, 0));

        assertTrue(policy.jobAdvancementPending());
        assertEquals("west00", policy.pickDoor(JUNCTION_DOORS, mind, 10000, "player:1").name(),
                "Arec, over the unopened door east");
    }

    @Test
    void hasNoChiefToSeeAtSixtyNine() {
        aJunction();
        mind.saw("npc:2020011", "present_in", "map:20000", 4);
        aBanditAt(69);
        ReflexPolicy policy = new ReflexPolicy(new Random(1), Disposition.WANDERER);
        policy.decide(mind, world, 10);

        assertFalse(policy.jobAdvancementPending());
    }

    /**
     * "Remember #p1052001# from Kerning City? Go see him": the chief sends it to its second-job
     * instructor, and once they have spoken that errand is done - and the clone they set is next.
     */
    @Test
    void goesWhereTheChiefSendsItUntilTheyHaveSpoken() {
        aJunction();
        mind.saw("npc:2020011", "present_in", "map:20000", 4);
        mind.saw("npc:1052001", "present_in", "map:30000", 4);
        mind.hear("npc:2020011", "sends_you_to", "npc:1052001", 5);
        aBanditAt(70);
        ReflexPolicy policy = new ReflexPolicy(new Random(1), Disposition.WANDERER);
        policy.decide(mind, world, 10);
        policy.cameInAt(new Point(-500, 0));

        assertEquals("east00", policy.pickDoor(JUNCTION_DOORS, mind, 10000, "player:1").name(),
                "to the Dark Lord, not back to Arec");

        mind.take(new Observation.MapEntered(11, 30000, 0));
        mind.take(new Observation.DialogueShown(12, 1052001, "There you are.", 0));
        mind.take(new Observation.MapEntered(13, 10000, 0));
        world.update(new Observation.MapEntered(13, 10000, 0));
        ReflexPolicy after = new ReflexPolicy(new Random(1), Disposition.WANDERER);
        after.decide(mind, world, 13);

        assertTrue(after.jobAdvancementPending(), "on to the Dark Lord's Door of Dimension");
        assertNotEquals("map:30000", after.errandMap(), "not back to the Dark Lord");
    }

    /**
     * Told where somebody talks is not talking to them: Agent2, sent by Arec to the Dark Lord,
     * heard itself and two others whisper that he talks in Kerning City, took that for having
     * seen him, and never went.
     */
    @Test
    void aWhisperIsNoConversation() {
        aJunction();
        mind.take(new Observation.MapEntered(5, 30000, 0));
        mind.take(new Observation.DialogueShown(5, 1052001, "There you are.", 0));
        mind.take(new Observation.MapEntered(6, 10000, 0));
        mind.saw("npc:2020011", "present_in", "map:20000", 6);
        mind.hear("npc:2020011", "sends_you_to", "npc:1052001", 7);
        mind.take(new Observation.WhisperHeard(8, "Agent2", "!know npc:1052001 talks_in map:30000"));
        mind.hear("npc:1052001", "talks_in", "map:30000", 8);
        aBanditAt(70);
        ReflexPolicy policy = new ReflexPolicy(new Random(1), Disposition.WANDERER);
        policy.decide(mind, world, 10);

        assertTrue(policy.jobAdvancementPending(), "still to see the Dark Lord");
        assertEquals(5, ReflexPolicy.lastHeardFrom(mind, "npc:1052001"), "the conversation, not the whisper");
    }

    /** In Orbis Station's hall, sent over the sea: the ticket first, from the booth there. */
    @Test
    void buysTheTicketInTheHallBeforeAskingTheUsher() {
        orbisStationAndBeyond();
        world.update(new Observation.MapEntered(10, ORBIS_STATION, 0));
        world.update(new Observation.StatsChanged(10, Map.of("LEVEL", 70, "JOB", 420)));
        world.update(new Observation.NpcAppeared(10, 7001, 2012000, new Point(100, 0)));
        world.update(new Observation.NpcAppeared(10, 7002, 2012006, new Point(-100, 0)));
        ReflexPolicy policy = new ReflexPolicy(new Random(1), Disposition.WANDERER);
        policy.decide(mind, world, 11);

        Policy.Decision decision = policy.decide(mind, world, 12);

        assertEquals("get what the ride costs from npc:2012000", decision.goal());
    }

    /**
     * Back in the hall after going to and fro between it and Orbis, it still goes for the
     * ticket: the way on from the hall is the usher's ride, not the door back. Dropping where
     * it was going on every crossing left Agent2 walking between Orbis and the station, and
     * wandering Orbis in between, for hours.
     */
    @Test
    void goesOnForTheTicketAfterCrossingToAndFroWithOrbis() {
        orbisStationAndBeyond();
        mind.infer(KnownWorld.portalRef(200000000, "top00"), "leads_to", KnownWorld.mapRef(ORBIS_STATION), 6);
        mind.infer(KnownWorld.portalRef(ORBIS_STATION, "west00"), "leads_to", "map:200000000", 6);
        ReflexPolicy policy = new ReflexPolicy(new Random(1), Disposition.FORAGER);
        long tick = 10;
        for (int crossing = 0; crossing < 5; crossing++) {
            boolean intoTheHall = crossing % 2 == 0;
            world.update(new Observation.MapEntered(tick, intoTheHall ? 200000000 : ORBIS_STATION, 0));
            world.update(new Observation.StatsChanged(tick, Map.of("LEVEL", 101, "JOB", 420)));
            policy.decide(mind, world, tick++);
        }
        world.update(new Observation.MapEntered(tick, ORBIS_STATION, 0));
        world.update(new Observation.StatsChanged(tick, Map.of("LEVEL", 101, "JOB", 420)));
        world.update(new Observation.NpcAppeared(tick, 7001, 2012000, new Point(100, 0)));
        world.update(new Observation.NpcAppeared(tick, 7002, 2012006, new Point(-100, 0)));
        Policy.Decision decision = policy.decide(mind, world, tick++);
        assertTrue(policy.bouncing(), "it has been going to and fro");

        decision = policy.decide(mind, world, tick);

        assertEquals("get what the ride costs from npc:2012000", decision.goal());
    }

    /**
     * And in Orbis after going to and fro, the door back up to the station is still the way to
     * the ticket: struck off as the way back, it left nothing but wandering.
     */
    @Test
    void takesTheDoorBackToTheStationForTheTicketAfterCrossingToAndFro() {
        orbisStationAndBeyond();
        mind.infer(KnownWorld.portalRef(200000000, "top00"), "leads_to", KnownWorld.mapRef(ORBIS_STATION), 6);
        mind.infer(KnownWorld.portalRef(ORBIS_STATION, "west00"), "leads_to", "map:200000000", 6);
        ReflexPolicy policy = new ReflexPolicy(new Random(1), Disposition.FORAGER);
        long tick = 10;
        for (int crossing = 0; crossing < 4; crossing++) {
            world.update(new Observation.MapEntered(tick, crossing % 2 == 0 ? ORBIS_STATION : 200000000, 0));
            world.update(new Observation.StatsChanged(tick, Map.of("LEVEL", 101, "JOB", 420)));
            policy.decide(mind, world, tick++);
        }
        assertTrue(policy.bouncing(), "it has been going to and fro");
        world.movedTo(Navigator.settleFrom(200000000, new Point(3000, -1180)).orElseThrow());

        List<String> goals = new ArrayList<>();
        for (int step = 0; step < 5; step++) {
            goals.add(policy.decide(mind, world, tick++).goal());
        }

        assertTrue(goals.stream().anyMatch(goal -> goal.contains("top00")), goals.toString());
    }

    /** On the platform without one, back to the hall for it rather than asking Rini. */
    @Test
    void goesBackToTheHallForTheTicket() {
        orbisStationAndBeyond();
        mind.infer(KnownWorld.portalRef(200000111, "west00"), "leads_to", KnownWorld.mapRef(200000110), 6);
        mind.infer(KnownWorld.portalRef(200000110, "west00"), "leads_to", KnownWorld.mapRef(ORBIS_STATION), 6);
        world.update(new Observation.MapEntered(10, 200000111, 0));
        world.movedTo(Navigator.settleFrom(200000111, new Point(-900, 140)).orElseThrow());
        world.update(new Observation.StatsChanged(10, Map.of("LEVEL", 70, "JOB", 420)));
        world.update(new Observation.NpcAppeared(10, 7003, 2012001, new Point(200, 140)));
        ReflexPolicy policy = new ReflexPolicy(new Random(1), Disposition.WANDERER);
        policy.decide(mind, world, 11);

        Policy.Decision decision = policy.decide(mind, world, 12);

        assertTrue(decision.goal().contains("for the ticket"), decision.goal());
    }

    private static final int ORBIS_STATION = 200000100;

    /** Arec has sent a Bandit to the Dark Lord, who stands just past Ellinia Station. */
    private void orbisStationAndBeyond() {
        mind.take(new Observation.MapEntered(1, ORBIS_STATION, 0));
        mind.saw("npc:2020011", "present_in", "map:211000001", 2);
        mind.saw("npc:1052001", "present_in", "map:101000000", 2);
        mind.saw("npc:2012000", "present_in", KnownWorld.mapRef(ORBIS_STATION), 2);
        mind.hear("npc:2020011", "sends_you_to", "npc:1052001", 3);
        mind.infer(KnownWorld.portalRef(200000110, "east00"), "leads_to", KnownWorld.mapRef(200000111), 4);
        mind.infer(KnownWorld.portalRef(101000300, "out00"), "leads_to", KnownWorld.mapRef(101000000), 4);
    }

    /**
     * Sent across a sea it knows no walk over, it asks for a ride: Arec sent Agent2 to the Dark
     * Lord in Kerning City, and with no way from El Nath to Victoria it knew of on foot, it
     * went back to hunting.
     */
    @Test
    void ridesTowardsWhereTheChiefSendsItWhenThereIsNoWalkThere() {
        aJunction();
        mind.saw("npc:2020011", "present_in", "map:20000", 4);
        mind.saw("npc:1052001", "present_in", "map:50000", 4);
        // Like the two in El Nath whose rides reach Victoria, it stands in more than one town,
        // so its ride is no walk the known world counts; it has to be asked.
        mind.saw("npc:9000021", "present_in", "map:10000", 4);
        mind.saw("npc:9000021", "present_in", "map:60000", 4);
        mind.saw("npc:9000021", "takes_you_to", "map:50000", 4);
        mind.hear("npc:2020011", "sends_you_to", "npc:1052001", 5);
        aBanditAt(70);
        ReflexPolicy policy = new ReflexPolicy(new Random(1), Disposition.WANDERER);
        policy.decide(mind, world, 10);

        assertEquals(9000021, policy.rideWanted(), "the ride that lands where the Dark Lord is");
        assertTrue(policy.jobAdvancementPending());
    }

    /**
     * Nor does a price it can pay to somebody here hold the ride up: Agent2 kept a fare to
     * somebody in El Nath as its errand, and never asked for the ride to the Dark Lord.
     */
    @Test
    void ridesTowardsWhereTheChiefSendsItBeforeAnyPriceItCanPay() {
        aJunction();
        mind.saw("npc:2020011", "present_in", "map:20000", 4);
        mind.saw("npc:1052001", "present_in", "map:50000", 4);
        mind.saw("npc:9000021", "present_in", "map:10000", 4);
        mind.saw("npc:9000021", "present_in", "map:60000", 4);
        mind.saw("npc:9000021", "takes_you_to", "map:50000", 4);
        mind.saw("npc:2020003", "present_in", "map:20000", 4);
        mind.hear("npc:2020003", "wants_first", "1500 mesos", 4);
        mind.take(new Observation.StatsChanged(4, Map.of("MESO", 394000)));
        mind.hear("npc:2020011", "sends_you_to", "npc:1052001", 5);
        aBanditAt(70);
        ReflexPolicy policy = new ReflexPolicy(new Random(1), Disposition.WANDERER);
        policy.decide(mind, world, 10);

        assertEquals(9000021, policy.rideWanted(), "the ride, not the fare");
    }

    /**
     * In a pocket it knows no door out of, with nobody to ask for a ride, it reads a return
     * scroll: Agent1 spent hours between two of Orbis's Cloud Parks with its chief to see.
     */
    @Test
    void readsAReturnScrollOutOfAPocketWithNoRideInReach() {
        mind.saw("npc:2020008", "present_in", "map:211000001", 4);
        world.update(new Observation.MapEntered(10, 200070000, 0));
        world.update(new Observation.StatsChanged(10, Map.of("LEVEL", 71, "JOB", 110)));
        ReflexPolicy policy = new ReflexPolicy(new Random(1), Disposition.WANDERER);
        policy.decide(mind, world, 10);

        assertTrue(policy.readAReturnScroll(), "Orbis, where people with rides stand");

        policy.readTheScroll();
        assertFalse(policy.readAReturnScroll(), "and not again straight away");
    }

    /**
     * With nobody to ask for a ride and no scroll to read, it walks out by the door it has never
     * opened before it hunts: Agent1 hunted between Cloud Parks V and VI for days, past V's top door.
     */
    @Test
    void walksOutOfAPocketByTheDoorItHasNeverOpenedBeforeHunting() {
        cloudParksVAndVI();
        Point under = Navigator.settleFrom(CLOUD_PARK_V, new Point(698, 22)).orElseThrow();
        world.movedTo(under);
        world.update(new Observation.MonsterAppeared(11, 9001, 100100, new Point(under.x - 150, under.y)));
        ReflexPolicy policy = new ReflexPolicy(new Random(1), Disposition.FIGHTER);

        Policy.Decision decision = policy.decide(mind, world, 12);

        assertTrue(decision.goal().contains("top00") && decision.goal().contains("never opened"),
                decision.goal());
    }

    /** A scroll in the bag is the quicker way out, and that is read instead. */
    @Test
    void withAScrollToReadItDoesNotGoLookingForADoor() {
        cloudParksVAndVI();
        world.update(new Observation.InventoryShown(11, 0, Map.of(1, 24, 2, 24, 3, 24, 4, 24, 5, 24),
                List.of(new agents.percept.Item(2, 1, Shopkeeping.RETURN_SCROLL, 1, null))));
        world.movedTo(Navigator.settleFrom(CLOUD_PARK_V, new Point(698, 22)).orElseThrow());
        ReflexPolicy policy = new ReflexPolicy(new Random(1), Disposition.FIGHTER);

        Policy.Decision decision = policy.decide(mind, world, 12);

        assertTrue(policy.readAReturnScroll());
        assertFalse(decision.goal().contains("never opened"), decision.goal());
    }

    /**
     * The door never opened a map away: Agent3, in Sleepy Dungeon V, had only ever arrived in IV
     * at the door from V, below the rope up to IV's way out.
     */
    @Test
    void headsForTheNearestDoorItHasNeverOpened() {
        mind.saw("npc:2020010", "present_in", "map:211000001", 4);
        int four = 105040304;
        int five = 105040305;
        mind.take(new Observation.MapEntered(5, four, 0));
        mind.take(new Observation.MapEntered(6, five, 0));
        mind.infer(KnownWorld.portalRef(four, "in00"), "leads_to", KnownWorld.mapRef(five), 6);
        mind.infer(KnownWorld.portalRef(five, "out00"), "leads_to", KnownWorld.mapRef(four), 6);
        mind.infer(KnownWorld.portalRef(five, "hiden00"), "leads_to", KnownWorld.mapRef(105040306), 6);
        mind.saw(KnownWorld.mapRef(four), "has_door", "in00", 6);
        mind.saw(KnownWorld.mapRef(four), "has_door", "out00", 6);
        world.update(new Observation.MapEntered(10, five, 0));
        world.update(new Observation.StatsChanged(10, Map.of("LEVEL", 84, "JOB", 310)));
        ReflexPolicy policy = new ReflexPolicy(new Random(1), Disposition.FORAGER);
        policy.decide(mind, world, 10);

        List<WorldModel.PortalTarget> doors = List.of(
                new WorldModel.PortalTarget("out00", new Point(-200, 0)),
                new WorldModel.PortalTarget("hiden00", new Point(200, 0)));
        assertEquals("out00", policy.pickDoor(doors, mind, five, "player:1").name());
    }

    private static final int CLOUD_PARK_V = 200070000;

    /** A Fighter at 71 that knows Cloud Parks V and VI and nothing of Orbis or El Nath. */
    private void cloudParksVAndVI() {
        mind.saw("npc:2020008", "present_in", "map:211000001", 4);
        mind.take(new Observation.MapEntered(5, 200080000, 0));
        mind.take(new Observation.MapEntered(6, CLOUD_PARK_V, 0));
        mind.infer(KnownWorld.portalRef(CLOUD_PARK_V, "under00"), "leads_to", KnownWorld.mapRef(200080000), 6);
        mind.infer(KnownWorld.portalRef(200080000, "top00"), "leads_to", KnownWorld.mapRef(CLOUD_PARK_V), 6);
        world.update(new Observation.MapEntered(10, CLOUD_PARK_V, 0));
        world.update(new Observation.StatsChanged(10, Map.of("LEVEL", 71, "JOB", 110)));
    }

    /** Due its third job with no scrolls home, and somebody known to sell them: business. */
    @Test
    void goesForScrollsHomeOnceDueItsThirdJob() {
        mind.take(new Observation.ShopOpened(2, 1012000, List.of(
                new Observation.ShopOpened.ShopItem(0, Shopkeeping.RETURN_SCROLL, 400))));
        world.update(new Observation.InventoryShown(2, 100_000, Map.of(1, 24, 2, 24, 3, 24, 4, 24, 5, 24),
                List.of(new agents.percept.Item(1, -11, 1332000, 1, null))));     // a dagger in hand
        world.update(new Observation.StatsChanged(2, Map.of("LEVEL", 70, "JOB", 420)));

        assertTrue(ReflexPolicy.needsAShop(world, mind, 4));

        world.update(new Observation.StatsChanged(3, Map.of("LEVEL", 69)));
        assertFalse(ReflexPolicy.needsAShop(world, mind, 4), "not before then");
    }

    @Test
    void readsNoScrollWithNothingToCrossFor() {
        world.update(new Observation.MapEntered(10, 200070000, 0));
        world.update(new Observation.StatsChanged(10, Map.of("LEVEL", 69, "JOB", 110)));
        ReflexPolicy policy = new ReflexPolicy(new Random(1), Disposition.WANDERER);
        policy.decide(mind, world, 10);

        assertFalse(policy.readAReturnScroll());
    }

    /** Once it has been there since being told, the instruction is spent. */
    @Test
    void anInstructionIsSpentOnceCarriedOut() {
        aJunction();
        mind.hear("npc:1022000", "sends_you_to", "map:20000", 5);
        mind.take(new Observation.MapEntered(6, 20000, 0));
        mind.take(new Observation.MapEntered(7, 10000, 0));
        world.update(new Observation.MapEntered(7, 10000, 0));
        ReflexPolicy policy = new ReflexPolicy(new Random(1), Disposition.WANDERER);
        policy.decide(mind, world, 8);
        policy.cameInAt(new Point(-500, 0));

        assertEquals("east00", policy.pickDoor(JUNCTION_DOORS, mind, 10000, "player:1").name());
    }

    /**
     * A first-job warrior at 30 goes back to whoever trained it - which is how the second job
     * begins - and not again until it has something new to show them.
     */
    @Test
    void goesBackToItsTrainerWhenItHasGrown() {
        aJunction();
        // Trained in its own room at 20000, then walked back to the junction.
        mind.take(new Observation.MapEntered(4, 20000, 0));
        mind.take(new Observation.DialogueShown(4, 1022000, "Go, young Warrior!", 0));
        mind.saw("self", "trained_by", "npc:1022000", 4);
        mind.take(new Observation.MapEntered(5, 10000, 0));
        mind.take(new Observation.StatsChanged(9, Map.of("LEVEL", 30, "JOB", 100)));
        world.update(new Observation.MapEntered(10, 10000, 0));
        world.update(new Observation.StatsChanged(10, Map.of("LEVEL", 30, "JOB", 100)));
        ReflexPolicy policy = new ReflexPolicy(new Random(1), Disposition.WANDERER);
        policy.decide(mind, world, 10);
        policy.cameInAt(new Point(-500, 0));

        assertEquals("west00", policy.pickDoor(JUNCTION_DOORS, mind, 10000, "player:1").name(),
                "level 30 since they last spoke: back to the one who trained it");
    }

    /**
     * A fare it can pay is no reason to put off its second job. Agent1, level 35 with 394,000
     * mesos, held the Lith Harbor taxi's fare as its errand for good and never went back to
     * Athena Pierce.
     */
    @Test
    void goesBackToItsTrainerBeforeAnyFareItCanPay() {
        aJunction();
        mind.take(new Observation.MapEntered(4, 20000, 0));
        mind.take(new Observation.DialogueShown(4, 1022000, "Go, young Warrior!", 0));
        mind.saw("self", "trained_by", "npc:1022000", 4);
        mind.saw("npc:1002002", "present_in", "map:30000", 4);
        mind.hear("npc:1002002", "wants_first", "1500 mesos", 4);
        mind.take(new Observation.MapEntered(5, 10000, 0));
        mind.take(new Observation.StatsChanged(9, Map.of("LEVEL", 30, "JOB", 100, "MESO", 394000)));
        world.update(new Observation.MapEntered(10, 10000, 0));
        world.update(new Observation.StatsChanged(10, Map.of("LEVEL", 30, "JOB", 100)));
        ReflexPolicy policy = new ReflexPolicy(new Random(1), Disposition.WANDERER);
        policy.decide(mind, world, 10);
        policy.cameInAt(new Point(-500, 0));

        assertEquals("west00", policy.pickDoor(JUNCTION_DOORS, mind, 10000, "player:1").name(),
                "the trainer is west; the taxi fare east waits");
    }

    /**
     * A beginner holds out for whoever named the stats a calling asks for, and an NPC it cannot
     * get back to is no errand at all. Agent0, rich on Victoria at level 17, held Shanks's fare
     * home as its errand - one-way, unreachable - and never went to the job statues.
     */
    @Test
    void aBeginnerGoesToTheStatueNotTheFareOrTheFerryHome() {
        aJunction();
        mind.saw("npc:22000", "present_in", "map:60000", 1);
        mind.hear("npc:22000", "wants_first", "150 mesos", 1);
        mind.saw("npc:1002002", "present_in", "map:30000", 2);
        mind.hear("npc:1002002", "wants_first", "1500 mesos", 2);
        mind.saw("npc:9201123", "present_in", "map:20000", 3);
        mind.hear("npc:9201123", "wants_first", "level 10, STR 35", 3);
        world.update(new Observation.MapEntered(10, 10000, 0));
        world.update(new Observation.StatsChanged(10, Map.of("LEVEL", 17, "JOB", 0, "STR", 57, "DEX", 40)));
        world.update(new Observation.InventoryShown(10, 120000, Map.of(1, 24, 2, 24, 3, 24, 4, 24, 5, 24), List.of()));
        mind.take(new Observation.StatsChanged(10, Map.of("LEVEL", 17, "JOB", 0, "MESO", 120000)));
        ReflexPolicy policy = new ReflexPolicy(new Random(1), Disposition.WANDERER);
        policy.decide(mind, world, 11);

        assertEquals("map:20000", policy.errandMap(), "the Warrior Statue, whose STR 35 it has");
    }

    /** A wanderer is cut out to be a Bowman; the Pirate's statue, nearer, is not for it. */
    @Test
    void aBeginnerGoesToTheCallingThatSuitsIt() {
        aJunction();
        mind.saw("npc:9201127", "present_in", "map:30000", 2);
        mind.hear("npc:9201127", "wants_first", "level 10, DEX 20", 2);
        mind.saw("npc:9201127", "offers_calling", "pirate", 2);
        mind.saw("npc:9201124", "present_in", "map:20000", 3);
        mind.hear("npc:9201124", "wants_first", "level 10, DEX 25", 3);
        mind.saw("npc:9201124", "offers_calling", "bowman", 3);
        world.update(new Observation.MapEntered(10, 10000, 0));
        world.update(new Observation.StatsChanged(10, Map.of("LEVEL", 17, "JOB", 0, "STR", 57, "DEX", 40)));
        ReflexPolicy policy = new ReflexPolicy(new Random(1), Disposition.WANDERER);
        policy.decide(mind, world, 11);

        assertEquals("map:20000", policy.errandMap(), "the Bowman's statue");
    }

    /** A jobless fighter at 18 goes to the statue before the medal quest that never finishes. */
    @Test
    void aBeginnerGoesForACallingBeforeAQuestHandIn() {
        aJunction();
        mind.take(new Observation.QuestStateChanged(2, 1021, 1));
        mind.saw("npc:2000", "present_in", "map:30000", 2);
        mind.saw("npc:9201123", "present_in", "map:20000", 3);
        mind.hear("npc:9201123", "wants_first", "level 10, STR 35", 3);
        world.update(new Observation.MapEntered(10, 10000, 0));
        world.update(new Observation.StatsChanged(10, Map.of("LEVEL", 18, "JOB", 0, "STR", 89, "DEX", 13)));
        ReflexPolicy policy = new ReflexPolicy(new Random(1), Disposition.FIGHTER);
        policy.decide(mind, world, 11);

        assertEquals("map:20000", policy.errandMap(), "the statue, not Roger");
    }

    /** With its calling to go and get, where a model would rather it went waits. */
    @Test
    void aModelsDestinationWaitsWhileACallingIsPending() {
        aJunction();
        mind.saw("npc:9201124", "present_in", "map:20000", 3);
        mind.hear("npc:9201124", "wants_first", "level 10, DEX 25", 3);
        mind.saw("npc:9201124", "offers_calling", "bowman", 3);
        world.update(new Observation.MapEntered(10, 10000, 0));
        world.update(new Observation.StatsChanged(10, Map.of("LEVEL", 17, "JOB", 0, "STR", 57, "DEX", 40)));
        ReflexPolicy policy = new ReflexPolicy(new Random(1), Disposition.WANDERER);
        policy.decide(mind, world, 11);
        assertTrue(policy.jobAdvancementPending());

        policy.headFor("map:30000", "the model liked it");

        assertFalse(policy.destination().filter("map:30000"::equals).isPresent(),
                "the Bowman's statue first");
    }

    /** Happyville is off limits: no route goes through it, nor ends there. */
    @Test
    void happyvilleIsNeverSomewhereToGo() {
        assertTrue(KnownWorld.isOffLimits("map:209000000"));
        assertFalse(KnownWorld.isOffLimits("map:100000000"));
    }

    /** Five DEX short of Bowman, a wanderer hunts what it would otherwise walk past. */
    @Test
    void aBeginnerShortOfItsCallingsStatsGoesHunting() {
        world.update(new Observation.StatsChanged(1, Map.of("LEVEL", 13, "JOB", 0, "STR", 57, "DEX", 20, "INT", 4, "LUK", 4)));
        world.update(new Observation.MonsterAppeared(2, 9001, 100100, new Point(400, 0)));
        ReflexPolicy wanderer = new ReflexPolicy(new Random(1), Disposition.WANDERER);

        Intent intent = wanderer.decide(mind, world, 3).intent();

        assertTrue(intent instanceof Intent.MoveTo move && move.destination().x == 400
                || intent instanceof Intent.Attack, "after the snail: " + intent);
    }

    /** A Bowman at 17, a wanderer by temperament, hunts on the way to its second job. */
    @Test
    void aFirstJobShortOfTheSecondGoesHunting() {
        world.update(new Observation.StatsChanged(1, Map.of("LEVEL", 17, "JOB", 300, "STR", 12, "DEX", 85, "INT", 4, "LUK", 4)));
        world.update(new Observation.MonsterAppeared(2, 9001, 100100, new Point(400, 0)));
        ReflexPolicy wanderer = new ReflexPolicy(new Random(1), Disposition.WANDERER);

        Intent intent = wanderer.decide(mind, world, 3).intent();

        assertTrue(intent instanceof Intent.MoveTo move && move.destination().x == 400
                || intent instanceof Intent.Attack, "after the snail: " + intent);
    }

    /** A quest is offered only to whoever its marker would show for: level, job, earlier quests. */
    @Test
    void onlyQuestsThatCouldBeStartedAreOffered() {
        assertFalse(QuestBoard.canStart(2073, 20, 300, q -> null), "level 23 and up");
        assertTrue(QuestBoard.canStart(2073, 25, 300, q -> null));
        assertFalse(QuestBoard.canStart(2136, 30, 100, q -> null), "for Bowmen only");
    }

    @Test
    void thirtyOfWhatWasAskedForIsWhatWasAskedFor() {
        java.util.function.IntUnaryOperator twelveMarbles = id -> id == 4031013 ? 12 : 0;
        java.util.function.IntUnaryOperator thirtyMarbles = id -> id == 4031013 ? 30 : 0;

        assertFalse(ReflexPolicy.canPay("30 item:4031013", 30, 0, twelveMarbles));
        assertTrue(ReflexPolicy.canPay("30 item:4031013", 30, 0, thirtyMarbles));
    }

    /**
     * Grown since its trainer last spoke, but carrying the trainer's letter: the letter goes to
     * whoever the trainer named before the trainer is gone back to. The other way round, Athena
     * Pierce was visited every few minutes and her letter never reached the Road to the Dungeon.
     */
    @Test
    void takesTheTrainersLetterOnBeforeGoingBackToTheTrainer() {
        aJunction();
        mind.take(new Observation.MapEntered(4, 20000, 0));
        mind.take(new Observation.DialogueShown(4, 1022000, "Please get this letter to the instructor.", 0));
        mind.saw("self", "trained_by", "npc:1022000", 4);
        mind.saw("item:4031008", "given_by", "npc:1022000", 4);
        mind.hear("npc:1022000", "sends_you_to", "npc:1072000", 4);
        mind.saw("npc:1072000", "present_in", "map:30000", 4);
        mind.take(new Observation.MapEntered(5, 10000, 0));
        mind.take(new Observation.StatsChanged(9, Map.of("LEVEL", 30, "JOB", 100)));
        world.update(new Observation.MapEntered(10, 10000, 0));
        world.update(new Observation.StatsChanged(10, Map.of("LEVEL", 30, "JOB", 100)));
        world.update(new Observation.InventoryShown(10, 0, Map.of(1, 24, 2, 24, 3, 24, 4, 24, 5, 24),
                List.of(new agents.percept.Item(4, 1, 4031008, 1, null))));
        ReflexPolicy policy = new ReflexPolicy(new Random(1), Disposition.WANDERER);
        policy.decide(mind, world, 10);
        policy.cameInAt(new Point(-500, 0));

        assertEquals("east00", policy.pickDoor(JUNCTION_DOORS, mind, 10000, "player:1").name(),
                "the letter to the instructor at 30000, not back to the trainer at 20000");
    }

    /** Having shown them already, there is nothing to go back for until something else changes. */
    @Test
    void doesNotKeepGoingBackToATrainerItHasAlreadyShown() {
        aJunction();
        mind.take(new Observation.MapEntered(4, 20000, 0));
        mind.take(new Observation.DialogueShown(4, 1022000, "Go, young Warrior!", 0));
        mind.saw("self", "trained_by", "npc:1022000", 4);
        mind.take(new Observation.StatsChanged(9, Map.of("LEVEL", 30, "JOB", 100)));
        mind.take(new Observation.DialogueShown(10, 1022000, "The progress you have made is astonishing.", 0));
        mind.take(new Observation.MapEntered(11, 10000, 0));
        world.update(new Observation.MapEntered(11, 10000, 0));
        world.update(new Observation.StatsChanged(11, Map.of("LEVEL", 30, "JOB", 100)));
        ReflexPolicy policy = new ReflexPolicy(new Random(1), Disposition.WANDERER);
        policy.decide(mind, world, 12);
        policy.cameInAt(new Point(-500, 0));

        assertEquals("east00", policy.pickDoor(JUNCTION_DOORS, mind, 10000, "player:1").name(),
                "it has spoken to its trainer since reaching 30, so the unopened door wins");
    }

    private WorldModel hurt(int hp, int maxHp, boolean potions) {
        world.update(new Observation.StatsChanged(2, Map.of("HP", hp, "MAXHP", maxHp)));
        world.update(new Observation.InventoryShown(2, 0, Map.of(1, 24, 2, 24, 3, 24, 4, 24, 5, 24),
                potions ? List.of(new agents.percept.Item(2, 1, 2000000, 5, null)) : List.of()));
        world.update(new Observation.MonsterAppeared(3, 9001, 100100, new Point(20, 0)));
        return world;
    }

    /** Six deaths in two hours: at a fifth of its health, with nothing to drink, it went on fighting. */
    @Test
    void backsAwayWhenHurtWithNothingToDrink() {
        hurt(30, 150, false);
        ReflexPolicy fighter = new ReflexPolicy(new Random(1), Disposition.FIGHTER);

        Policy.Decision decision = fighter.decide(mind, world, 4);

        assertFalse(decision.intent() instanceof Intent.Attack, "hit a monster at 30/150 with nothing to drink");
        Point to = assertInstanceOf(Intent.MoveTo.class, decision.intent()).destination();
        assertTrue(to.x < 0, "backed towards the monster rather than away: " + to);
    }

    /** With a potion in the bag and health not yet dire, drinking is Survival's job and fighting goes on. */
    @Test
    void keepsFightingWhenItHasSomethingToDrink() {
        hurt(45, 150, true);
        ReflexPolicy fighter = new ReflexPolicy(new Random(1), Disposition.FIGHTER);

        assertInstanceOf(Intent.Attack.class, fighter.decide(mind, world, 4).intent());
    }

    @Test
    void backsOffWhenBadlyHurtEvenWithSomethingToDrink() {
        hurt(20, 150, true);
        ReflexPolicy fighter = new ReflexPolicy(new Random(1), Disposition.FIGHTER);

        assertFalse(fighter.decide(mind, world, 4).intent() instanceof Intent.Attack);
    }

    /** Revived at a sixth of its health, it walked straight back into the tunnel it died in. */
    @Test
    void restsBeforeSettingOffWhenHurtWithNothingToDrink() {
        aJunction();
        world.update(new Observation.MapEntered(5, 10000, 0));
        world.update(new Observation.StatsChanged(5, Map.of("HP", 50, "MAXHP", 295)));
        world.update(new Observation.InventoryShown(5, 0, Map.of(1, 24, 2, 24, 3, 24, 4, 24, 5, 24), List.of()));
        ReflexPolicy wanderer = new ReflexPolicy(new Random(1), Disposition.WANDERER);
        wanderer.headFor(KnownWorld.mapRef(30000), "somewhere the model chose");

        for (int decision = 6; decision < 40; decision++) {
            Policy.Decision d = wanderer.decide(mind, world, decision);
            assertFalse(d.goal().startsWith("walk to a way out") || d.intent() instanceof Intent.EnterPortal,
                    "set off at 50/295 with nothing to drink: " + d.goal());
        }
    }

    /** The plan that killed it is not the plan to resume. */
    @Test
    void forgetsWhereItWasGoingWhenItDies() {
        aJunction();
        world.update(new Observation.MapEntered(5, 10000, 0));
        world.update(new Observation.StatsChanged(5, Map.of("LEVEL", 18, "HP", 290, "MAXHP", 295)));
        mind.take(new Observation.StatsChanged(5, Map.of("LEVEL", 18)));
        ReflexPolicy wanderer = new ReflexPolicy(new Random(1), Disposition.WANDERER);
        wanderer.decide(mind, world, 6);
        wanderer.headFor(KnownWorld.mapRef(30000), "somewhere the model chose");

        mind.saw("map:105050000", "killed_you_at_level", "18", 7);
        wanderer.decide(mind, world, 8);

        assertEquals(Optional.empty(), wanderer.destination());
    }

    /** With nothing better to do, the last resort used to be any door that works - including into the tunnel. */
    @Test
    void neverTakesADoorIntoSomewhereThatKeepsKillingIt() {
        aJunction();
        mind.saw(KnownWorld.mapRef(30000), "has_door", "south00", 4);
        mind.infer(KnownWorld.portalRef(30000, "north00"), "leads_to", KnownWorld.mapRef(10000), 4);
        mind.infer(KnownWorld.portalRef(30000, "south00"), "leads_to", KnownWorld.mapRef(10000), 4);
        mind.take(new Observation.StatsChanged(4, Map.of("LEVEL", 18)));
        mind.saw(KnownWorld.mapRef(30000), "killed_you_at_level", "18", 4);
        mind.take(new Observation.MapEntered(5, 10000, 0));     // a second death, another moment
        mind.saw(KnownWorld.mapRef(30000), "killed_you_at_level", "18", 5);
        world.update(new Observation.MapEntered(6, 10000, 0));
        world.update(new Observation.StatsChanged(6, Map.of("LEVEL", 18, "HP", 290, "MAXHP", 295)));
        ReflexPolicy wanderer = new ReflexPolicy(new Random(1), Disposition.WANDERER);
        wanderer.decide(mind, world, 7);
        wanderer.cameInAt(new Point(-500, 0));

        assertEquals("west00", wanderer.pickDoor(JUNCTION_DOORS, mind, 10000, "player:1").name(),
                "east00 leads into the map that killed it twice");
    }

    /**
     * A pet-food shop has no potions. Agent2 walked back to one for them about forty times an
     * hour, came away with the same 392 mesos every time, and went back.
     */
    @Test
    void doesNotGoBackToAShopThatWasNoUseWhileNothingHasChanged() {
        fullBagNextToAShopkeeper(20);
        mind.saw("npc:1012000", "shop_was_no_use", "100", 3);

        String goal = policy.decide(mind, world, 4).goal();

        assertFalse(goal.contains("sell what I cannot carry"),
                "went straight back to a shop that did nothing for it, with the same 100 mesos: " + goal);
    }

    /** With different money it might be of use again, so it is worth another look. */
    @Test
    void triesTheShopAgainOnceItsMoneyHasChanged() {
        fullBagNextToAShopkeeper(20);
        mind.saw("npc:1012000", "shop_was_no_use", "40", 3);

        Intent intent = policy.decide(mind, world, 4).intent();

        assertEquals(1012000, assertInstanceOf(Intent.TalkTo.class, intent).npcId());
    }

    /** Nothing worth going to, so any door will do - but not the one it just came through. */
    @Test
    void theLastResortDoesNotGoStraightBack() {
        // Made-up maps with nothing in Map.wz, so no doors are seen but the ones given here.
        int hub = 990000001, before = 990000002, other = 990000003;
        mind.take(new Observation.MapEntered(1, before, 0));
        mind.take(new Observation.MapEntered(2, other, 0));
        mind.take(new Observation.MapEntered(3, hub, 0));
        for (String door : new String[]{"west00", "east00"}) {
            mind.saw(KnownWorld.mapRef(hub), "has_door", door, 4);
        }
        mind.infer(KnownWorld.portalRef(hub, "west00"), "leads_to", KnownWorld.mapRef(before), 4);
        mind.infer(KnownWorld.portalRef(hub, "east00"), "leads_to", KnownWorld.mapRef(other), 4);
        ReflexPolicy wanderer = new ReflexPolicy(new Random(1), Disposition.WANDERER);
        world.update(new Observation.MapEntered(5, before, 0));
        wanderer.decide(mind, world, 5);
        world.update(new Observation.MapEntered(6, hub, 0));       // came in from `before`
        wanderer.decide(mind, world, 6);
        wanderer.cameInAt(new Point(500, 0));                       // beside east00, so "onward" alone says west

        assertEquals("east00", wanderer.pickDoor(JUNCTION_DOORS, mind, hub, "player:1").name(),
                "west00 goes straight back to where it just came from");
    }

    /**
     * The new generation's first ten minutes: three agents crossing between Southperry and
     * Split Road every second and a half, each map's best door pointing at the other. Once it
     * is going back and forth, the way back is not taken while there is another.
     */
    @Test
    void stopsGoingBackAndForthBetweenTwoMaps() {
        int hub = 990000001, before = 990000002, other = 990000003;
        mind.take(new Observation.MapEntered(1, other, 0));
        for (String door : new String[]{"west00", "east00"}) {
            mind.saw(KnownWorld.mapRef(hub), "has_door", door, 2);
        }
        mind.infer(KnownWorld.portalRef(hub, "west00"), "leads_to", KnownWorld.mapRef(before), 2);
        mind.infer(KnownWorld.portalRef(hub, "east00"), "leads_to", KnownWorld.mapRef(other), 2);
        mind.saw(KnownWorld.mapRef(before), "has_door", "north00", 2);    // a reason to go back west
        ReflexPolicy wanderer = new ReflexPolicy(new Random(1), Disposition.WANDERER);
        int tick = 3;
        for (int map : new int[]{hub, before, hub, before, hub}) {
            world.update(new Observation.MapEntered(tick, map, 0));
            mind.take(new Observation.MapEntered(tick, map, 0));
            wanderer.decide(mind, world, tick++);
        }
        assertTrue(wanderer.bouncing());
        wanderer.cameInAt(new Point(500, 0));

        assertEquals("east00", wanderer.pickDoor(JUNCTION_DOORS, mind, hub, "player:1").name(),
                "the unopened door beyond west00 would draw it back to the map it keeps bouncing to");
    }

    /** Silence found once, in a conversation that had jammed, should not be believed for ever. */
    @Test
    void findingSomebodySilentWearsOff() {
        mind.take(new Observation.MapEntered(1, 10000, 0));
        mind.saw("npc:1061100", "does_not_answer", "true", 1);
        assertTrue(ReflexPolicy.doesNotAnswer(mind).contains("npc:1061100"));

        mind.take(new Observation.MapEntered(1 + ReflexPolicy.SILENCE_LASTS, 10000, 0));

        assertFalse(ReflexPolicy.doesNotAnswer(mind).contains("npc:1061100"),
                "an hour on, it is worth saying hello again");
    }

    /**
     * Agent0, a level-33 thief in its trainer's room, started quests with the Dark Lord again
     * and again and never once opened a conversation, which is where the second job is offered.
     */
    @Test
    void talksToItsTrainerRatherThanTakingTheirQuest() {
        mind.take(new Observation.MapEntered(1, 103000003, 0));
        mind.take(new Observation.DialogueShown(2, 1052001, "Go now, and live as a proud Thief.", 0));
        mind.saw("self", "trained_by", "npc:1052001", 2);
        mind.take(new Observation.StatsChanged(5, Map.of("LEVEL", 33, "JOB", 400)));
        world.update(new Observation.MapEntered(6, 103000003, 0));
        world.update(new Observation.StatsChanged(6, Map.of("LEVEL", 33, "JOB", 400)));
        world.movedTo(new Point(0, 128));
        world.update(new Observation.NpcAppeared(6, 5000, 1052001, new Point(20, 128)));
        ReflexPolicy wanderer = new ReflexPolicy(new Random(1), Disposition.WANDERER);

        Policy.Decision decision = wanderer.decide(mind, world, 7);

        assertInstanceOf(Intent.TalkTo.class, decision.intent(),
                "did not go to hear what comes next: " + decision.goal() + " " + decision.considered());
        assertEquals(1052001, ((Intent.TalkTo) decision.intent()).npcId());
    }
    /**
     * Four minutes among monsters at level 45, 1500 experience earned and 300 of it lost to
     * dying: on leaving, what the field paid a minute is written down against the level.
     */
    @Test
    void writesDownWhatAFieldPaidOnLeavingIt() {
        long[] now = {0};
        ReflexPolicy measuring = new ReflexPolicy(new Random(1), Disposition.FIGHTER);
        measuring.clock(() -> now[0]);
        world.update(new Observation.StatsChanged(1, Map.of("LEVEL", 45, "EXP", 5000)));
        world.update(new Observation.MonsterAppeared(2, 9001, 100100, new Point(400, 0)));
        measuring.decide(mind, world, 2);

        for (int i = 0; i < 3; i++) {
            mind.take(new Observation.ExpGained(3 + i, 500));
        }
        world.update(new Observation.StatsChanged(6, Map.of("EXP", 6200)));
        measuring.decide(mind, world, 6);
        world.update(new Observation.StatsChanged(7, Map.of("EXP", 5900)));
        now[0] = 4 * 60_000;
        world.update(new Observation.MapEntered(8, 20000, 0));
        measuring.decide(mind, world, 8);

        assertTrue(mind.semantic().liveBeliefs().stream().anyMatch(b -> b.subject().equals("map:10000")
                        && b.predicate().equals(agents.world.Yields.EARNS_PER_MINUTE)
                        && b.object().equals("45:300")),
                "(1500 - 300) / 4 minutes");
    }

    /** A minute in a field on the way through says nothing about the field. */
    @Test
    void aFieldPassedThroughIsNotMeasured() {
        long[] now = {0};
        ReflexPolicy measuring = new ReflexPolicy(new Random(1), Disposition.FIGHTER);
        measuring.clock(() -> now[0]);
        world.update(new Observation.StatsChanged(1, Map.of("LEVEL", 45)));
        world.update(new Observation.MonsterAppeared(2, 9001, 100100, new Point(400, 0)));
        measuring.decide(mind, world, 2);
        now[0] = 60_000;
        world.update(new Observation.MapEntered(3, 20000, 0));
        measuring.decide(mind, world, 3);

        assertFalse(mind.semantic().liveBeliefs().stream()
                .anyMatch(b -> b.predicate().equals(agents.world.Yields.EARNS_PER_MINUTE)));
    }
    /** What Cherry took for the boat is what she wants first: one ticket. */
    @Test
    void readsTheItemARideCosts() {
        mind.take(new Observation.MapEntered(1, 101000301, 0));
        mind.saw("npc:1032008", "wants_first", "1 item:4031045", 1);

        int[] price = ReflexPolicy.itemPrice(mind, "npc:1032008").orElseThrow();

        assertEquals(4031045, price[0]);
        assertEquals(1, price[1]);
        assertTrue(ReflexPolicy.itemPrice(mind, "npc:1032007").isEmpty());
    }

    /** Shanks's 150 mesos, misread as 150 red potions, is not a price to go and fetch. */
    @Test
    void onlyATicketLikeThingIsARidesPrice() {
        mind.take(new Observation.MapEntered(1, 2000000, 0));
        mind.hear("npc:22000", "wants_first", "150 item:2000000", 1);

        assertTrue(ReflexPolicy.itemPrice(mind, "npc:22000").isEmpty());
    }

    /** Level 48 needs 483,532: at 313 a minute that is more than a day, at 5,000 under two hours. */
    @Test
    void moreThanTwoHoursALevelIsLevellingStalled() {
        assertTrue(ReflexPolicy.hoursToLevel(48, 0, 313) > ReflexPolicy.STALLED_HOURS);
        assertTrue(ReflexPolicy.hoursToLevel(48, 0, 2000) > ReflexPolicy.STALLED_HOURS);
        assertTrue(ReflexPolicy.hoursToLevel(48, 0, 5000) < ReflexPolicy.STALLED_HOURS);
        assertEquals(Double.POSITIVE_INFINITY, ReflexPolicy.hoursToLevel(48, 0, 0));
    }

    /**
     * Measured at 50 a minute somewhere, with nowhere better known: at level 45, levelling has
     * stalled, and an offer to be taken somewhere is worth a yes.
     */
    @Test
    void slowLevellingWithNothingBetterOnFootIsStalled() {
        ReflexPolicy measuring = new ReflexPolicy(new Random(1), Disposition.FIGHTER);
        world.update(new Observation.StatsChanged(1, Map.of("LEVEL", 45, "EXP", 0)));
        mind.take(new Observation.MapEntered(1, 10000, 0));
        mind.saw("map:10000", agents.world.Yields.EARNS_PER_MINUTE, agents.world.Yields.measurement(45, 50), 1);

        measuring.decide(mind, world, 2);

        assertTrue(measuring.levellingStalled());
    }

    @Test
    void levellingIsNotStalledBeforeAnythingIsMeasured() {
        ReflexPolicy measuring = new ReflexPolicy(new Random(1), Disposition.FIGHTER);
        world.update(new Observation.StatsChanged(1, Map.of("LEVEL", 45, "EXP", 0)));

        measuring.decide(mind, world, 2);

        assertFalse(measuring.levellingStalled());
    }
    /** Two two-minute visits to the same field are four minutes there: enough to write down. */
    @Test
    void shortVisitsToTheSameFieldAddUp() {
        long[] now = {0};
        ReflexPolicy measuring = new ReflexPolicy(new Random(1), Disposition.FIGHTER);
        measuring.clock(() -> now[0]);
        world.update(new Observation.StatsChanged(1, Map.of("LEVEL", 5)));
        world.update(new Observation.MonsterAppeared(2, 9001, 100100, new Point(400, 0)));
        measuring.decide(mind, world, 2);
        mind.take(new Observation.ExpGained(3, 40));
        now[0] = 2 * 60_000;
        world.update(new Observation.MapEntered(4, 20000, 0));
        measuring.decide(mind, world, 4);

        assertFalse(mind.semantic().liveBeliefs().stream()
                .anyMatch(b -> b.predicate().equals(agents.world.Yields.EARNS_PER_MINUTE)), "two minutes is not enough");

        now[0] = 3 * 60_000;
        world.update(new Observation.MapEntered(5, 10000, 0));
        world.update(new Observation.MonsterAppeared(6, 9002, 100100, new Point(400, 0)));
        measuring.decide(mind, world, 6);
        mind.take(new Observation.ExpGained(7, 40));
        now[0] = 5 * 60_000;
        world.update(new Observation.MapEntered(8, 20000, 0));
        measuring.decide(mind, world, 8);

        assertTrue(mind.semantic().liveBeliefs().stream().anyMatch(b -> b.subject().equals("map:10000")
                && b.predicate().equals(agents.world.Yields.EARNS_PER_MINUTE) && b.object().equals("5:20")),
                "80 over four minutes in map:10000");
    }
    /**
     * The Thief's statue sends people to Kerning City, and whoever there has not been heard yet
     * might be the one who gives the calling - so Alex, standing there unheard, is gone to.
     */
    private Intent aBeginnerFromTheThiefsStatueMeetsAlex(boolean knownSilent) {
        return aBeginnerAtLevelFromTheThiefsStatueMeetsAlex(10, knownSilent, new ReflexPolicy(new Random(1), Disposition.FORAGER));
    }

    private Intent aBeginnerAtLevelFromTheThiefsStatueMeetsAlex(int level, boolean knownSilent, ReflexPolicy policy) {
        world.update(new Observation.MapEntered(1, 103000000, 0));
        world.update(new Observation.StatsChanged(1, Map.of("LEVEL", level, "JOB", 0)));
        mind.take(new Observation.MapEntered(1, 103000000, 0));
        mind.saw("npc:9201126", "offers_calling", "thief", 1);
        mind.hear("npc:9201126", "sends_you_to", "map:103000000", 1);
        mind.saw("npc:1052000", "present_in", "map:103000000", 1);
        if (knownSilent) {
            mind.saw("npc:1052000", "does_not_answer", "true", 1);
        }
        world.update(new Observation.NpcAppeared(2, 7001, 1052000, new Point(20, 0)));
        return policy.decide(mind, world, 2).intent();
    }

    /**
     * Not before the calling can be taken: a new generation knows every instructor by hearsay
     * and has heard none of them itself, and at level 1 all four agents walked off to the
     * instructors' rooms instead of hunting.
     */
    @Test
    void noCallingErrandBeforeTheLevelItCanBeTakenAt() {
        ReflexPolicy policy = new ReflexPolicy(new Random(1), Disposition.FORAGER);
        aBeginnerAtLevelFromTheThiefsStatueMeetsAlex(5, false, policy);

        assertFalse(policy.jobAdvancementPending(), "a Thief's calling waits for level 10");
        assertEquals(8, ReflexPolicy.firstJobLevel("magician"));
        assertEquals(10, ReflexPolicy.firstJobLevel("thief"));
    }

    private static boolean towardsAlex(Intent intent) {
        return intent instanceof Intent.TalkTo talk && talk.npcId() == 1052000
                || intent instanceof Intent.MoveTo move && move.destination().equals(new Point(20, 0));
    }

    @Test
    void somebodyUnheardWhereACallingIsGivenIsGoneTo() {
        Intent intent = aBeginnerFromTheThiefsStatueMeetsAlex(false);

        assertTrue(towardsAlex(intent), "goes to Alex: " + intent);
    }

    /** Alex has no script and never answers: he is not who gives the calling, however unheard. */
    @Test
    void somebodyWhoNeverAnswersIsNotTakenForTheOneWhoGivesTheCalling() {
        Intent intent = aBeginnerFromTheThiefsStatueMeetsAlex(true);

        assertFalse(towardsAlex(intent), "leaves Alex be: " + intent);
    }
    /**
     * Heading somewhere whose way starts with somebody's ride, with the ride not to be asked
     * just now: no door is the way, so none is taken. Agent3 took last-resort doors around
     * Ellinia for six hours instead.
     */
    @Test
    void whenTheWayOnIsARideNoLastResortDoorIsTaken() {
        aJunction();
        mind.saw(KnownWorld.rideRef(10000, 1032005), "ride_to", "map:40000", 4);
        mind.saw("monster:1", "present_in", "map:40000", 4);
        world.update(new Observation.MapEntered(5, 10000, 0));
        ReflexPolicy policy = new ReflexPolicy(new Random(1), Disposition.TALKER);
        policy.decide(mind, world, 5);
        policy.headFor("map:40000", "the Ant Tunnel");
        policy.cameInAt(new Point(-500, 0));

        assertEquals(null, policy.pickDoor(JUNCTION_DOORS, mind, 10000, "player:1"),
                "the way to map:40000 is the cab, not a door");
    }
    /**
     * Told to go and take passage from map:20000, an agent levelling well - so never stalled -
     * goes there anyway, and says yes to what is offered on the way.
     */
    @Test
    void toldToTakePassageItGoes() {
        aJunction();
        mind.hear("self", ReflexPolicy.TOLD_TO_TRAVEL_FROM, "map:20000", 4);
        world.update(new Observation.MapEntered(5, 10000, 0));
        world.update(new Observation.StatsChanged(5, Map.of("LEVEL", 48, "JOB", 110)));
        ReflexPolicy policy = new ReflexPolicy(new Random(1), Disposition.FIGHTER);
        policy.decide(mind, world, 5);
        policy.cameInAt(new Point(500, 0));

        assertTrue(policy.levellingStalled(), "told to go, it answers offers with a yes");
        assertEquals("west00", policy.pickDoor(JUNCTION_DOORS, mind, 10000, "player:1").name(),
                "to map:20000, where it was told to take passage");
    }

    /** In Ossyria the order is carried out. */
    @Test
    void aTravelOrderEndsInOssyria() {
        mind.take(new Observation.MapEntered(1, 200000100, 0));
        mind.hear("self", ReflexPolicy.TOLD_TO_TRAVEL_FROM, "map:101000300", 1);
        world.update(new Observation.MapEntered(2, 200000100, 0));
        world.update(new Observation.StatsChanged(2, Map.of("LEVEL", 48, "JOB", 110)));
        ReflexPolicy policy = new ReflexPolicy(new Random(1), Disposition.FIGHTER);
        policy.decide(mind, world, 2);

        assertFalse(policy.levellingStalled(), "in Orbis Station, nothing left to obey");
    }
    /** Where it was told to take passage from, there is no door out: it waits there. */
    @Test
    void whereItWasToldToTakePassageItWaits() {
        aJunction();
        mind.hear("self", ReflexPolicy.TOLD_TO_TRAVEL_FROM, "map:10000", 4);
        world.update(new Observation.MapEntered(5, 10000, 0));
        world.update(new Observation.StatsChanged(5, Map.of("LEVEL", 48, "JOB", 110)));
        ReflexPolicy policy = new ReflexPolicy(new Random(1), Disposition.FIGHTER);
        policy.urge("door", 500);

        for (int i = 0; i < 10; i++) {
            Policy.Decision decision = policy.decide(mind, world, 5 + i);
            assertFalse(decision.intent() instanceof Intent.EnterPortal || decision.goal().startsWith("walk to a way out"),
                    "decision " + i + ": " + decision.goal());
        }
    }
    /**
     * Somewhere it has never hunted - just off the boat - knowing nowhere to hunt within reach
     * is not levelling stalled: it explores rather than look for passage back.
     */
    @Test
    void nowhereToHuntKnownIsUnexploredNotStalled() {
        aJunction();
        mind.saw("map:99", agents.world.Yields.EARNS_PER_MINUTE, agents.world.Yields.measurement(48, 100), 4);
        mind.saw("monster:1", "present_in", "map:99", 4);
        world.update(new Observation.MapEntered(5, 10000, 0));
        world.update(new Observation.StatsChanged(5, Map.of("LEVEL", 48, "JOB", 110, "EXP", 0)));
        ReflexPolicy policy = new ReflexPolicy(new Random(1), Disposition.FIGHTER);

        policy.decide(mind, world, 5);

        assertFalse(policy.levellingStalled(), "the hunting it knows is beyond reach: explore, not leave");
    }

    /**
     * Two monsters gone after by turns and neither ever hit: each switch is not a fresh
     * chase with a fresh progress watch, and in time chasing stops.
     */
    @Test
    void chasingMonstersByTurnsAndNeverHittingOneIsGivenUp() {
        ReflexPolicy policy = new ReflexPolicy(new Random(1), Disposition.FIGHTER);
        int chasesLate = 0;
        for (int i = 0; i < 1000; i++) {
            Point where = i % 2 == 0 ? new Point(300, 0) : new Point(-300, 0);
            world.update(new Observation.MonsterAppeared(2 + i, 9001, 100100, where));
            String goal = policy.decide(mind, world, 2 + i).goal();
            if (i >= 500 && goal.startsWith("get closer to the thing")) {
                chasesLate++;
            }
        }
        assertEquals(0, chasesLate, "a chase that never lands a hit is called off");
    }

    /**
     * The way up to a monster on a ledge starts by walking away from it: a chase begun just
     * inside pursuit range is not dropped as soon as the detour takes it just outside.
     */
    @Test
    void aChaseUnderWayGoesOnPastWhereItWouldHaveBegun() {
        ReflexPolicy policy = new ReflexPolicy(new Random(1), Disposition.FIGHTER);   // range 732
        world.update(new Observation.MonsterAppeared(2, 9001, 100100, new Point(700, 0)));
        assertEquals("get closer to the thing I can see", policy.decide(mind, world, 2).goal());

        world.movedTo(new Point(-80, 0));   // 780 off now, towards the rope
        assertEquals("get closer to the thing I can see", policy.decide(mind, world, 3).goal(),
                "the chase goes on round the detour");

        ReflexPolicy fresh = new ReflexPolicy(new Random(1), Disposition.FIGHTER);
        assertNotEquals("get closer to the thing I can see", fresh.decide(mind, world, 4).goal(),
                "nothing that far off is set off after");
    }

    /** Back and forth between the same two maps for good: the return scroll is the way out. */
    @Test
    void goingToAndFroForGoodReadsTheReturnScroll() {
        world.update(new Observation.StatsChanged(1, Map.of("LEVEL", 48, "JOB", 420)));
        ReflexPolicy policy = new ReflexPolicy(new Random(1), Disposition.FORAGER);
        boolean scroll = false;
        for (int i = 0; i < 24 && !scroll; i++) {
            int map = i % 2 == 0 ? 200000110 : 200000111;
            world.update(new Observation.MapEntered(2 + i, map, 0));
            policy.decide(mind, world, 2 + i);
            scroll = policy.readAReturnScroll();
        }
        assertTrue(scroll, "the pier and the tunnel lead only into each other: back to Orbis by scroll");
    }

    // A Cleric between Grendel (east) and the Forest of Evil II, where its Door of Dimension
    // stands (west), sent to Grendel by Robeira and already told about the clone.
    private static final int MAGICIANS_DOOR = 100040106;

    private void aClericToldAboutTheClone() {
        mind.take(new Observation.MapEntered(1, MAGICIANS_DOOR, 0));
        mind.take(new Observation.MapEntered(2, 30000, 0));
        mind.take(new Observation.MapEntered(3, 10000, 0));
        mind.infer(KnownWorld.portalRef(10000, "west00"), "leads_to", KnownWorld.mapRef(MAGICIANS_DOOR), 4);
        mind.infer(KnownWorld.portalRef(10000, "east00"), "leads_to", KnownWorld.mapRef(30000), 4);
        mind.saw("npc:2020009", "present_in", ThirdJob.CHIEFS_ROOM, 4);
        mind.saw("npc:1032001", "present_in", "map:30000", 4);
        mind.hear("npc:2020009", "sends_you_to", "npc:1032001", 5);
        mind.take(new Observation.MapEntered(11, 30000, 0));
        mind.take(new Observation.DialogueShown(12, 1032001, "There is an opening in the middle of a deep forest"
                + " of evil in Victoria Island, where it'll lead you to a secret passage.", 0));
        mind.take(new Observation.MapEntered(13, 10000, 0));
        world.update(new Observation.MapEntered(13, 10000, 0));
        world.update(new Observation.StatsChanged(13, Map.of("LEVEL", 85, "JOB", 230)));
    }

    private void carrying(int itemId, long tick) {
        world.update(new Observation.InventoryShown(tick, 0, Map.of(1, 24, 2, 24, 3, 24, 4, 24, 5, 24),
                itemId > 0 ? List.of(new agents.percept.Item(4, 1, itemId, 1, null)) : List.of()));
    }

    private String doorTaken(ReflexPolicy policy) {
        policy.cameInAt(new Point(0, 0));
        return policy.pickDoor(JUNCTION_DOORS, mind, 10000, "player:1").name();
    }

    /**
     * Grendel's "an opening in the middle of a deep forest of evil" names nowhere: having heard
     * it is no errand done, and the Door of Dimension it means is where it goes next.
     */
    @Test
    void goesToTheDoorOfDimensionOnceTheInstructorHasSetTheTest() {
        aClericToldAboutTheClone();
        ReflexPolicy policy = new ReflexPolicy(new Random(1), Disposition.WANDERER);
        policy.decide(mind, world, 14);

        assertTrue(policy.jobAdvancementPending(), "the clone is the rest of the errand");
        assertEquals("west00", doorTaken(policy), "to the Forest of Evil II, not back to Grendel");
    }

    @Test
    void takesTheCharmBackToTheInstructor() {
        aClericToldAboutTheClone();
        carrying(ThirdJob.CHARM, 14);
        ReflexPolicy policy = new ReflexPolicy(new Random(1), Disposition.WANDERER);
        policy.decide(mind, world, 14);

        assertEquals("east00", doorTaken(policy), "the Black Charm goes to Grendel");
    }

    /** The door says nothing whether or not it lets it in: found silent, Grendel sets the test again. */
    @Test
    void goesBackToTheInstructorWhenTheDoorWillNotOpen() {
        aClericToldAboutTheClone();
        mind.saw("npc:" + ThirdJob.DOOR, ReflexPolicy.DOOR_SILENT_IN, ThirdJob.doorFor(230), 14);
        ReflexPolicy policy = new ReflexPolicy(new Random(1), Disposition.WANDERER);
        policy.decide(mind, world, 15);

        assertEquals("east00", doorTaken(policy));
    }

    /** Silence at a Warrior's door, or the word of others, is not the Cleric's door shut. */
    @Test
    void keepsGoingToTheDoorWhenOnlySomebodyElsesWasSilent() {
        aClericToldAboutTheClone();
        mind.hear("npc:" + ThirdJob.DOOR, "does_not_answer", "true", 14);
        mind.saw("npc:" + ThirdJob.DOOR, ReflexPolicy.DOOR_SILENT_IN, ThirdJob.doorFor(110), 14);
        ReflexPolicy policy = new ReflexPolicy(new Random(1), Disposition.WANDERER);
        policy.decide(mind, world, 15);

        assertEquals("west00", doorTaken(policy), "on to the Forest of Evil II");
    }

    /** Once the necklace has gone to the chief, the clone is behind it, and not gone back to. */
    @Test
    void leavesTheCloneAloneOnceTheNecklaceIsEarned() {
        aClericToldAboutTheClone();
        carrying(ThirdJob.NECKLACE, 14);
        ReflexPolicy policy = new ReflexPolicy(new Random(1), Disposition.WANDERER);
        policy.decide(mind, world, 14);
        assertTrue(policy.jobAdvancementPending(), "the necklace goes to Robeira");

        carrying(-1, 20);
        ReflexPolicy after = new ReflexPolicy(new Random(1), Disposition.WANDERER);
        after.decide(mind, world, 20);

        assertFalse(after.jobAdvancementPending(), "handed in: not back through the door for another");
    }

    @Test
    void doesNotWalkOutOfTheClonesRoom() {
        aClericToldAboutTheClone();
        world.update(new Observation.MapEntered(14, 108010201, 0));
        ReflexPolicy policy = new ReflexPolicy(new Random(1), Disposition.WANDERER);
        policy.decide(mind, world, 14);

        assertFalse(policy.jobAdvancementPending(), "in with the clone, there is nowhere to go but the fight");
    }

    private void aClericWithScrolls(int scrolls) {
        mind.take(new Observation.MapEntered(1, 10000, 0));
        mind.saw("npc:1091002", "sells", "item:" + Shopkeeping.RETURN_SCROLL, 1);
        world.update(new Observation.MapEntered(2, 10000, 0));
        world.update(new Observation.StatsChanged(2, Map.of("LEVEL", 85, "JOB", 230)));
        world.update(new Observation.InventoryShown(2, 1_000_000, Map.of(1, 24, 2, 24, 3, 24, 4, 24, 5, 24),
                scrolls > 0 ? List.of(new agents.percept.Item(2, 1, Shopkeeping.RETURN_SCROLL, scrolls, null))
                        : List.of()));
    }

    /**
     * One scroll short is a reason to buy at a shop it is at, not to go to one: as a reason to
     * go, Agent3 went to the Nautilus for scrolls two hundred times in a day.
     */
    @Test
    void goesForReturnScrollsOnlyWithNoneLeft() {
        aClericWithScrolls(1);
        assertTrue(Shopkeeping.wantsReturnScrolls(world), "one short, so buys at a counter it is at");
        assertFalse(Shopkeeping.needsReturnScrolls(world), "but does not go to one for it");

        aClericWithScrolls(0);
        assertTrue(Shopkeeping.needsReturnScrolls(world), "none left");
    }

    /** Lith Harbor's Mr. Goldstein, priced by somebody else's whisper. */
    private void aPriceInLithHarbor(boolean whispered) {
        aJunction();
        mind.saw("npc:1002003", "present_in", "map:20000", 4);
        if (whispered) {
            mind.take(new Observation.WhisperHeard(5, "Agent2", "!know npc:1002003 wants_first 1500 mesos"));
        } else {
            mind.take(new Observation.DialogueShown(5, 1002003, "That'll be 1500 mesos.", 0));
        }
        mind.hear("npc:1002003", "wants_first", "1500 mesos", 5);
        world.update(new Observation.MapEntered(10, 10000, 0));
        world.update(new Observation.StatsChanged(10, Map.of("LEVEL", 50, "JOB", 230)));
        world.update(new Observation.InventoryShown(10, 120000, Map.of(1, 24, 2, 24, 3, 24, 4, 24, 5, 24), List.of()));
        mind.take(new Observation.StatsChanged(10, Map.of("LEVEL", 50, "JOB", 230, "MESO", 120000)));
    }

    /**
     * With a job, a price another agent passed on is no errand: Agent3 held whispered Lith
     * Harbor prices as its errand and went back there two hundred times in a day.
     */
    @Test
    void aWhisperedPriceIsNoErrandWithAJob() {
        aPriceInLithHarbor(true);
        ReflexPolicy policy = new ReflexPolicy(new Random(1), Disposition.WANDERER);
        policy.decide(mind, world, 11);

        assertNull(policy.errandMap());
    }

    @Test
    void aPriceNamedToItsFaceIsStillAnErrand() {
        aPriceInLithHarbor(false);
        ReflexPolicy policy = new ReflexPolicy(new Random(1), Disposition.WANDERER);
        policy.decide(mind, world, 11);

        assertEquals("map:20000", policy.errandMap());
    }

    @Test
    void aPriceIsNoErrandFromSomebodyWhoDoesNotAnswer() {
        aPriceInLithHarbor(false);
        mind.saw("npc:1002003", "does_not_answer", "true", 9);
        ReflexPolicy policy = new ReflexPolicy(new Random(1), Disposition.WANDERER);
        policy.decide(mind, world, 11);

        assertNull(policy.errandMap());
    }

    @Test
    void anotherDoorsSilenceDoesNotShutYourOwn() {
        mind.take(new Observation.MapEntered(1, 10000, 0));
        String thiefDoor = ThirdJob.doorFor(420);
        String warriorDoor = ThirdJob.doorFor(110);
        String door = "npc:" + ThirdJob.DOOR;
        // What Agent2 had: the door told of, and found silent, in a Warrior's Ant Tunnel Park.
        mind.hear(door, "does_not_answer", "true", 5);
        mind.saw(door, ReflexPolicy.DOOR_SILENT_IN, warriorDoor, 6);
        assertFalse(ReflexPolicy.doorSilentSince(mind, thiefDoor, 1),
                "silence at somebody else's door says nothing about a Bandit's");
        assertFalse(ReflexPolicy.doesNotAnswer(mind).contains(door),
                "and is no reason to stop greeting the door at all");

        mind.saw(door, ReflexPolicy.DOOR_SILENT_IN, thiefDoor, 7);
        assertTrue(ReflexPolicy.doorSilentSince(mind, thiefDoor, 1),
                "found silent at its own door, by itself, it goes back to its instructor");
        assertFalse(ReflexPolicy.doorSilentSince(mind, thiefDoor, 7),
                "but not over a silence from before the instructor last spoke");
    }

    @Test
    void aDoorSaidToBeSilentIsNotTakenOnTrust() {
        mind.take(new Observation.MapEntered(1, 10000, 0));
        String thiefDoor = ThirdJob.doorFor(420);
        mind.hear("npc:" + ThirdJob.DOOR, ReflexPolicy.DOOR_SILENT_IN, thiefDoor, 5);
        assertFalse(ReflexPolicy.doorSilentSince(mind, thiefDoor, 1));
    }

    @Test
    void otherSilentPeopleAreStillLeftAlone() {
        mind.take(new Observation.MapEntered(1, 10000, 0));
        mind.saw("npc:9000", "does_not_answer", "true", 5);
        assertTrue(ReflexPolicy.doesNotAnswer(mind).contains("npc:9000"));
    }
}
