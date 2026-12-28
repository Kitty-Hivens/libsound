package dev.hivens.libsound.audio

import dev.hivens.libsound.Fade
import dev.hivens.libsound.Hush
import dev.hivens.libsound.MediaRole
import dev.hivens.libsound.StreamId
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import java.util.concurrent.TimeUnit
import kotlin.random.Random

/**
 * The same players and the same person on two servers, one of which has a mixer
 * that turns the players down now and then. Once that is over nobody is to tell
 * the two apart, by the streams that are there or by the next one of anybody.
 *
 * What happens is made up, the same every time. No player has two streams at
 * once, since the server remembers whichever of them was set last, and a mixer
 * that puts both back sets them both.
 */
@Timeout(value = 120, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class HushComparisonTest {

    private enum class Kind(val hasRole: Boolean, val filesByRole: Boolean, val isNamed: Boolean) {
        NO_ROLE(hasRole = false, filesByRole = false, isNamed = false),
        ROLE(hasRole = true, filesByRole = false, isNamed = false),
        FILED_BY_ROLE(hasRole = true, filesByRole = true, isNamed = false),
        SET_BY_NAME(hasRole = false, filesByRole = false, isNamed = true),
    }

    private sealed interface Act {
        data class Play(val player: Int) : Act
        data class Stop(val player: Int) : Act
        data class Slide(val player: Int, val to: Float) : Act
        data class Press(val player: Int) : Act
        data class Down(val to: Float, val fade: Long) : Act
        data class Up(val at: Int) : Act
        data class Wait(val millis: Long) : Act
        data class SetByName(val player: Int, val to: Float) : Act
        data object Restore : Act
    }

    private class World(private val kind: Kind) {
        private val clock = ModelClock()
        private val hushed = ModelServer(clock, kind.filesByRole)
        private val left = ModelServer(clock, kind.filesByRole)
        private val changes = StreamChanges(hushed, clock)
        private val playing = LinkedHashMap<Int, StreamId>()
        private val startedAt = HashMap<StreamId, Long>()
        private val hushes = ArrayList<Hush>()

        fun play(act: Act) {
            when (act) {
                is Act.Play -> start(act.player)
                is Act.Stop -> stop(act.player)
                is Act.Slide -> byHand(act.player) { server, id -> server.set(id, listOf(act.to, act.to)) }
                is Act.Press -> playing[act.player]?.let { id ->
                    // A mute in the first second of a stream may be ours, handed on
                    // late, or a person's. A volume has a number to tell it by.
                    val age = clock.millis - startedAt.getValue(id)
                    if (age <= NEW_MILLIS) clock.pass(NEW_MILLIS + 1 - age)
                    // What a person sees is the server that is hushed.
                    val muted = !hushed.row(id).muted
                    byHand(act.player) { server, _ -> server.set(id, muted = muted) }
                }
                is Act.Down -> hushes += changes.hush(act.to, Fade(act.fade)) { true }
                is Act.Up -> if (hushes.isNotEmpty()) hushes.removeAt(act.at % hushes.size).close()
                is Act.Wait -> clock.pass(act.millis)
                is Act.SetByName -> playing[act.player]?.let { changes.setVolume(it, act.to) }
                Act.Restore -> changes.restoreAll()
            }
        }

        private fun start(player: Int) {
            if (player in playing) return
            // Where the server files by the role, all players have one memory.
            if (kind.filesByRole) playing.keys.toList().forEach(::stop)
            val role = MediaRole.MUSIC.takeIf { kind.hasRole }
            val id = hushed.open("player $player", role)
            left.open("player $player", role) shouldBe id
            playing[player] = id
            startedAt[id] = clock.millis
            changes.stir()
            // Heard of before anybody touches it. A server that files by the role
            // hands our mute to another player, and one that has been set since
            // cannot be told from a player its owner keeps muted.
            clock.pass(1)
        }

        private fun stop(player: Int) {
            val id = playing.remove(player) ?: return
            hushed.close(id)
            left.close(id)
            changes.stir()
        }

        /** The mixer hears of it before the person has done the next thing. */
        private fun byHand(player: Int, what: (ModelServer, StreamId) -> Unit) {
            val id = playing[player] ?: return
            listOf(hushed, left).forEach { what(it, id) }
            changes.stir()
            clock.pass(1)
        }

        /** What tells the two servers apart after everything has been given back, or null. */
        fun difference(): String? {
            clock.pass(5)
            hushes.forEach { it.close() }
            clock.pass(5_000)
            if (kind.isNamed) changes.restoreAll()
            differs("once all is given back")?.let { return it }
            for (player in 0 until PLAYERS) {
                stop(player)
                start(player)
                clock.pass(5_000)
                differs("with the next stream of player $player")?.let { return it }
            }
            changes.close()
            return differs("after the mixer") ?: "a timer is left".takeIf { clock.pending != 0 }
        }

        private fun differs(moment: String): String? = playing.values.firstNotNullOfOrNull { id ->
            val one = hushed.row(id)
            val other = left.row(id)
            val isSame = hushed.isSame(one.level, other.level) && one.muted == other.muted
            "$moment: ${one.application} is at ${one.level[0]}, muted ${one.muted}, and without a hush at ${other.level[0]}, muted ${other.muted}"
                .takeUnless { isSame }
        }
    }

    private fun differenceAfter(kind: Kind, acts: List<Act>): String? = try {
        World(kind).run {
            acts.forEach { play(it) }
            difference()
        }
    } catch (failure: Exception) {
        "it threw $failure"
    }

    private fun Random.act(kind: Kind): Act = when (nextInt(if (kind.isNamed) 20 else 18)) {
        0, 1, 2 -> Act.Play(nextInt(PLAYERS))
        3, 4 -> Act.Stop(nextInt(PLAYERS))
        // Where a slider with twenty places stops.
        5, 6 -> Act.Slide(nextInt(PLAYERS), nextInt(1, 21) / 20f)
        7, 8 -> Act.Press(nextInt(PLAYERS))
        9, 10, 11 -> Act.Down(listOf(0f, 0f, 0.2f, 0.5f).random(this), listOf(0L, 100L, 500L).random(this))
        12, 13 -> Act.Up(nextInt(4))
        14, 15, 16 -> Act.Wait(listOf(1L, 5L, 30L, 130L, 600L, 1_500L).random(this))
        17 -> if (nextInt(4) == 0) Act.Restore else Act.Wait(1_500)
        else -> Act.SetByName(nextInt(PLAYERS), nextInt(1, 21) / 21f)
    }

    /** As few of [acts] as still make a difference. */
    private fun shortest(kind: Kind, acts: List<Act>): List<Act> {
        val less = acts.indices.map { at -> acts.filterIndexed { index, _ -> index != at } }
            .firstOrNull { differenceAfter(kind, it) != null } ?: return acts
        return shortest(kind, less)
    }

    @Test
    fun `whatever happens during a hush, afterwards it is as though there had been none`() {
        Kind.entries.forEach { kind ->
            repeat(SEQUENCES) { seed ->
                val random = Random(seed)
                val acts = List(ACTS) { random.act(kind) }
                if (differenceAfter(kind, acts) != null) {
                    val fewest = shortest(kind, acts)
                    withClue("$kind, sequence $seed: $fewest") { differenceAfter(kind, fewest) shouldBe null }
                }
            }
        }
    }

    private companion object {
        const val PLAYERS = 3
        const val SEQUENCES = 2_000
        const val ACTS = 14
        const val NEW_MILLIS = 1_000L
    }
}
