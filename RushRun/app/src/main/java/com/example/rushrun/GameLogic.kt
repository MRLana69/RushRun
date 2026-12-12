package com.example.rushrun

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.random.Random

// Pure game logic. No android imports, so it can be compiled and simulated on a jvm.

// ---- tuning ---------------------------------------------------------------
const val LANES = 3
const val BASE_SPEED = 9f            // world units per second
const val MAX_SPEED = 22f
const val SPEED_RAMP = 0.1f          // speed gained per second survived
const val GRAVITY = 7.5f
const val JUMP_VEL = 2.7f            // apex ~0.49 normalized height, airtime ~0.72 s
const val FAST_FALL_VEL = -6f
const val ROLL_TIME = 0.7f
const val STUMBLE_TIME = 1.6f
const val STUMBLE_SPEED = 0.35f      // speed multiplier while stumbling
const val STUMBLE_GAP_COST = 2.2f    // chaser gap lost per stumble
const val MAX_GAP = 6f
const val GAP_REGEN = 0.25f          // chaser gap regained per second when clean
const val GAP_LOSS_STUMBLE = 0.8f    // chaser closes this much per second while stumbling
const val HOVER_ALT = 0.25f
const val JET_ALT = 0.9f
const val BARRIER_CLEAR = 0.3f       // barrier is cleared if player height >= this
const val GATE_CLEAR = 0.7f          // gate is cleared by roll; only jetpack clears by height
const val TRAIN_CLEAR = 0.85f        // only jetpack clears a train
const val PICK_HEIGHT = 0.25f        // coin taken when |playerHeight - coinHeight| < this
const val HIT_FRONT = 0.35f          // player occupies z in (HIT_BACK, HIT_FRONT)
const val HIT_BACK = -0.35f
const val CULL_Z = -3f
const val SPAWN_Z = 60f
const val FIRST_ROW_Z = 14f
const val MAGNET_Z = 10f
const val POWER_HOVER = 8f
const val POWER_MAGNET = 7f
const val POWER_JET = 6f
const val POWER_MULT = 10f

// ---- model ----------------------------------------------------------------
enum class Kind(val length: Float) {
    COIN(0.6f),
    BARRIER(1.2f),   // jump over, or stumble
    GATE(1.0f),      // roll under, or stumble
    TRAIN(8f),       // instant crash, change lanes
    POWERUP(0.8f),
}

enum class PowerKind { HOVERBOARD, MAGNET, JETPACK, MULTIPLIER, MYSTERY }

enum class Phase { READY, PLAYING, PAUSED, DEAD }

enum class DeathCause { NONE, TRAIN, CHASER }

class Item(
    val kind: Kind,
    val lane: Int,
    var z: Float,                 // near edge distance ahead of the player (negative = passed)
    val height: Float = 0f,       // coin height above ground (0 = ground coin)
    val power: PowerKind? = null, // only for POWERUP
)

class RunnerGame(seed: Long) {

    private val rnd = Random(seed)
    private val powerTimers = HashMap<PowerKind, Float>()
    private var elapsed = 0f
    private var lastRowZ = FIRST_ROW_Z
    private var jumpVel = 0f
    private var hoverAlt = 0f
    private var jetAlt = 0f

    val items = ArrayList<Item>()

    var phase: Phase = Phase.READY
        private set
    var lane: Int = 1
        private set
    var jumpY: Float = 0f
        private set
    var rollTimer: Float = 0f
        private set
    var distance: Float = 0f
        private set
    var score: Float = 0f
        private set
    var coins: Int = 0
        private set
    var speed: Float = BASE_SPEED
        private set
    var stumbleTimer: Float = 0f
        private set
    var chaserGap: Float = MAX_GAP
        private set
    var deathCause: DeathCause = DeathCause.NONE
        private set
    var lastPower: PowerKind? = null
        private set

    // ---- commands -------------------------------------------------------------

    fun startRun() {
        items.clear()
        powerTimers.clear()
        phase = Phase.PLAYING
        lane = 1
        jumpY = 0f
        jumpVel = 0f
        rollTimer = 0f
        distance = 0f
        score = 0f
        coins = 0
        elapsed = 0f
        speed = BASE_SPEED
        stumbleTimer = 0f
        chaserGap = MAX_GAP
        hoverAlt = 0f
        jetAlt = 0f
        lastPower = null
        deathCause = DeathCause.NONE
        lastRowZ = FIRST_ROW_Z
    }

    fun pause() {
        if (phase == Phase.PLAYING) phase = Phase.PAUSED
    }

    fun resume() {
        if (phase == Phase.PAUSED) phase = Phase.PLAYING
    }

    fun changeLane(dir: Int) {
        if (phase != Phase.PLAYING) return
        lane = (lane + dir).coerceIn(0, LANES - 1)
    }

    fun jump() {
        if (phase != Phase.PLAYING || isOn(PowerKind.JETPACK)) return
        if (jumpY == 0f) {
            rollTimer = 0f
            jumpVel = JUMP_VEL
        }
    }

    fun roll() {
        if (phase != Phase.PLAYING) return
        if (jumpY > 0f) {
            jumpVel = min(jumpVel, FAST_FALL_VEL)   // slam down
        } else {
            rollTimer = ROLL_TIME
        }
    }

    // ---- queries --------------------------------------------------------------

    fun isOn(p: PowerKind): Boolean = powerLeft(p) > 0f

    fun powerLeft(p: PowerKind): Float = powerTimers[p] ?: 0f

    fun powerDuration(p: PowerKind): Float = when (p) {
        PowerKind.HOVERBOARD -> POWER_HOVER
        PowerKind.MAGNET -> POWER_MAGNET
        PowerKind.JETPACK -> POWER_JET
        PowerKind.MULTIPLIER -> POWER_MULT
        PowerKind.MYSTERY -> 0f
    }

    fun playerHeight(): Float = max(jumpY, max(hoverAlt, jetAlt))

    fun isStumbling(): Boolean = stumbleTimer > 0f

    fun currentScore(): Int = score.toInt()

    // ---- simulation -----------------------------------------------------------

    fun update(rawDt: Float) {
        if (phase != Phase.PLAYING) return
        val dt = min(rawDt, 0.05f)
        elapsed += dt
        tickPowers(dt)
        tickPhysics(dt)

        if (stumbleTimer > 0f) {
            stumbleTimer -= dt
            chaserGap -= GAP_LOSS_STUMBLE * dt
        } else {
            chaserGap = min(MAX_GAP, chaserGap + GAP_REGEN * dt)
        }
        if (chaserGap <= 0f) {
            crashed(DeathCause.CHASER)
            return
        }

        speed = min(MAX_SPEED, BASE_SPEED + elapsed * SPEED_RAMP)
        val dz = speed * dt * (if (stumbleTimer > 0f) STUMBLE_SPEED else 1f)
        distance += dz
        score += dz * scoreMult()

        for (item in items) {
            item.z -= dz
        }
        lastRowZ -= dz
        while (lastRowZ < SPAWN_Z) {
            lastRowZ += 9f + rnd.nextFloat() * 4f
            spawnRow(lastRowZ)
        }

        resolveCollisions()
    }

    private fun scoreMult(): Float = if (isOn(PowerKind.MULTIPLIER)) 2f else 1f

    private fun tickPowers(dt: Float) {
        for (k in powerTimers.keys.toList()) {
            val left = (powerTimers[k] ?: 0f) - dt
            if (left <= 0f) {
                powerTimers.remove(k)
            } else {
                powerTimers[k] = left
            }
        }
    }

    private fun tickPhysics(dt: Float) {
        if (rollTimer > 0f) rollTimer -= dt

        if (jumpY > 0f || jumpVel > 0f) {
            jumpVel -= GRAVITY * dt
            jumpY += jumpVel * dt
            if (jumpY <= 0f) {
                jumpY = 0f
                jumpVel = 0f
            }
        }

        val hoverTarget = if (isOn(PowerKind.HOVERBOARD)) HOVER_ALT else 0f
        hoverAlt += (hoverTarget - hoverAlt) * min(1f, dt * 8f)
        val jetTarget = if (isOn(PowerKind.JETPACK)) JET_ALT else 0f
        jetAlt += (jetTarget - jetAlt) * min(1f, dt * 4f)
    }

    private fun shielded(kind: Kind): Boolean = when (kind) {
        Kind.BARRIER, Kind.GATE -> isOn(PowerKind.HOVERBOARD) || isOn(PowerKind.JETPACK)
        else -> false
    }

    private fun resolveCollisions() {
        val iter = items.iterator()
        while (iter.hasNext()) {
            if (phase != Phase.PLAYING) return
            val item = iter.next()
            val zFar = item.z + item.kind.length

            if (zFar < CULL_Z) {
                iter.remove()
                continue
            }

            // magnet pulls coins from neighbouring lanes too
            if (item.kind == Kind.COIN && isOn(PowerKind.MAGNET) &&
                abs(item.lane - lane) <= 1 && item.z < MAGNET_Z && zFar > -1f
            ) {
                collectCoin()
                iter.remove()
                continue
            }

            if (item.lane != lane || item.z >= HIT_FRONT || zFar <= HIT_BACK) continue

            val h = playerHeight()
            when (item.kind) {
                Kind.COIN -> if (abs(h - item.height) < PICK_HEIGHT) {
                    collectCoin()
                    iter.remove()
                }
                Kind.POWERUP -> {
                    grantPower(item.power ?: PowerKind.MYSTERY)
                    iter.remove()
                }
                Kind.TRAIN -> if (h < TRAIN_CLEAR) {
                    crashed(DeathCause.TRAIN)
                }
                Kind.BARRIER -> if (!shielded(Kind.BARRIER) && h < BARRIER_CLEAR) {
                    iter.remove()
                    stumble()
                }
                Kind.GATE -> if (!shielded(Kind.GATE) && rollTimer <= 0f && h < GATE_CLEAR) {
                    iter.remove()
                    stumble()
                }
            }
        }
    }

    private fun collectCoin() {
        coins++
        score += 10f * scoreMult()
    }

    private fun stumble() {
        stumbleTimer = STUMBLE_TIME
        chaserGap -= STUMBLE_GAP_COST
        if (chaserGap <= 0f) crashed(DeathCause.CHASER)
    }

    private fun crashed(cause: DeathCause) {
        phase = Phase.DEAD
        deathCause = cause
    }

    private fun grantPower(p: PowerKind) {
        val picked = if (p == PowerKind.MYSTERY) {
            PowerKind.entries.filter { it != PowerKind.MYSTERY }.random(rnd)
        } else {
            p
        }
        powerTimers[picked] = powerDuration(picked)
        lastPower = picked
    }

    // ---- spawning -------------------------------------------------------------

    private fun spawnRow(z: Float) {
        val roll = rnd.nextInt(100)
        when {
            roll < 22 -> coinLine(z)
            roll < 36 -> coinArc(z)
            roll < 52 -> items.add(Item(Kind.BARRIER, rnd.nextInt(LANES), z))
            roll < 64 -> items.add(Item(Kind.GATE, rnd.nextInt(LANES), z))
            roll < 74 -> items.add(Item(Kind.TRAIN, rnd.nextInt(LANES), z))
            roll < 86 -> doubleBlock(z)
            else -> powerBox(z)
        }
    }

    private fun coinLine(z: Float) {
        val l = rnd.nextInt(LANES)
        for (i in 0 until 6) {
            items.add(Item(Kind.COIN, l, z + i * 1.5f))
        }
    }

    // coins follow a jump parabola: ground at the ends, peak in the middle
    private fun coinArc(z: Float) {
        val l = rnd.nextInt(LANES)
        for (i in 0..4) {
            val t = i / 4f
            val u = 2f * t - 1f
            items.add(Item(Kind.COIN, l, z + t * 6f, 0.5f * (1f - u * u)))
        }
    }

    // two lanes blocked, one always open
    private fun doubleBlock(z: Float) {
        val free = rnd.nextInt(LANES)
        for (l in 0 until LANES) {
            if (l == free) continue
            val r = rnd.nextInt(10)
            val kind = when {
                r < 5 -> Kind.BARRIER
                r < 8 -> Kind.GATE
                else -> Kind.TRAIN
            }
            items.add(Item(kind, l, z))
        }
    }

    private fun powerBox(z: Float) {
        val l = rnd.nextInt(LANES)
        val r = rnd.nextInt(10)
        val power = when {
            r < 2 -> PowerKind.HOVERBOARD
            r < 4 -> PowerKind.MAGNET
            r < 5 -> PowerKind.JETPACK
            r < 7 -> PowerKind.MULTIPLIER
            else -> PowerKind.MYSTERY
        }
        items.add(Item(Kind.POWERUP, l, z, 0f, power))
        items.add(Item(Kind.COIN, l, z + 1.5f))
        items.add(Item(Kind.COIN, l, z + 3f))
    }
}
