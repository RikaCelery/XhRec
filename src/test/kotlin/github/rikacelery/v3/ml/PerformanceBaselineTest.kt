package github.rikacelery.v3.ml

import org.junit.jupiter.api.Test
import java.io.File
import kotlin.io.path.createTempDirectory
import kotlin.random.Random
import kotlin.system.measureNanoTime
import kotlin.system.measureTimeMillis
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class PerformanceBaselineTest {

    private val rng = Random(42)

    private fun regressionDataset(n: Int): Pair<Array<DoubleArray>, DoubleArray> {
        val x = Array(n) { i ->
            doubleArrayOf(
                (i % 24).toDouble(),
                (i % 7).toDouble(),
                if ((i % 7) >= 5) 1.0 else 0.0,
                rng.nextDouble() * 100,
                rng.nextDouble() * 300,
                rng.nextDouble() * 60,
                rng.nextInt(5).toDouble(),
                if (rng.nextDouble() < 0.5) -1.0 else rng.nextDouble() * 200,
                rng.nextDouble() * 300,
                rng.nextDouble() * 300,
                if (rng.nextDouble() < 0.9) 1.0 else 0.0
            )
        }
        val y = DoubleArray(n) { i ->
            100.0 + (i % 24) * 8.0 + rng.nextDouble() * 40.0
        }
        return x to y
    }

    private fun fmtMs(ms: Long): String = when {
        ms < 1 -> "<1ms"
        ms < 1000 -> ms.toString() + "ms"
        else -> "%.2fs".format(ms / 1000.0)
    }

    @Test
    fun baseline_train_and_infer() {
        // The 4000-row case used to be in this curve; it dominated the class's runtime and the
        // assertion below (trees were produced, inference stays above its floor) does not depend on
        // it. The printed curve still shows the growth.
        val sizes = intArrayOf(500, 1000, 2000)
        println()
        println("=== GBDT TRAIN BASELINE (regression, 40 trees, depth 4, minLeaf 6) ===")
        var lastModel: Gbdt.Model? = null
        for (n in sizes) {
            val (x, y) = regressionDataset(n)
            val g = Gbdt(task = Gbdt.Task.REGRESSION, nTrees = 40, maxDepth = 4, minLeaf = 6)
            val ms = measureTimeMillis {
                lastModel = g.train(x, y, List(11) { "f" + it })
            }
            println("  train n=" + n.toString().padStart(5) + "  ->  " + fmtMs(ms))
        }

        val model = lastModel!!
        val g = Gbdt(task = Gbdt.Task.REGRESSION)
        val (tx, _) = regressionDataset(1)
        val feature = tx[0]
        assertTrue(model.trees.isNotEmpty(), "training must produce trees")
        assertTrue(g.predict(model, feature).isFinite(), "a prediction must be a finite number")
        repeat(1000) { g.predict(model, feature) }

        // Enough iterations for a throughput estimate with three orders of magnitude of headroom
        // over the floor below; 200k just made the test slower.
        val iters = 50_000
        val nanos = measureNanoTime {
            repeat(iters) { g.predict(model, feature) }
        }
        val perPredictNs = nanos.toDouble() / iters
        val perPredictUs = perPredictNs / 1000.0
        val throughput = 1_000_000_000.0 / perPredictNs
        assertTrue(perPredictNs.isFinite() && perPredictNs > 0.0, "predict must take measurable time")
        // A deliberately loose floor: this guards against a catastrophic regression, not a benchmark.
        assertTrue(throughput > 1_000.0, "inference should exceed 1k ops/s, was ${throughput.toLong()}")
        println()
        println("=== GBDT INFER BASELINE ===")
        println("  trees=" + model.trees.size + ", nodes total=" + model.trees.sumOf { it.nodes.size })
        println("  predict: " + "%.2f".format(perPredictUs) + " us/op  (" + "%.0f".format(throughput) + " ops/s)")
    }

    @Test
    fun baseline_binary_and_persist() {
        val n = 2000
        val x = Array(n) { i ->
            val h = (i % 24).toDouble()
            doubleArrayOf(
                h,
                (i % 7).toDouble(),
                if ((i % 7) >= 5) 1.0 else 0.0,
                rng.nextDouble() * 100,
                rng.nextDouble(),
                rng.nextDouble(),
                rng.nextDouble(),
                rng.nextDouble() * 720,
                kotlin.math.ln((rng.nextInt(50) + 1).toDouble())
            )
        }
        val y = DoubleArray(n) { i -> if ((i % 24) in 19..22) 1.0 else 0.0 }

        val dir = createTempDirectory("ml-perf").toFile()
        try {
            val g = Gbdt(task = Gbdt.Task.BINARY, nTrees = 40, maxDepth = 4, minLeaf = 6)
            val ms = measureTimeMillis { g.train(x, y, List(9) { "f" + it }) }
            println()
            println("=== BINARY TRAIN + PERSIST BASELINE (n=" + n + ") ===")
            println("  train binary n=" + n + "  ->  " + fmtMs(ms))

            val model = g.train(x, y, List(9) { "f" + it })
            assertTrue(model.trees.isNotEmpty(), "binary training must produce trees")
            val saveMs = measureTimeMillis { Gbdt.save(model, File(dir, "m.json")) }
            val fileSize = File(dir, "m.json").length()
            assertTrue(fileSize > 0, "the model file must be written")
            println("  save model  ->  " + fmtMs(saveMs) + " (" + "%.1f".format(fileSize / 1024.0) + " KB)")

            val loadMs = measureTimeMillis { Gbdt.load(File(dir, "m.json")) }
            println("  load model  ->  " + fmtMs(loadMs))

            val loaded = Gbdt.load(File(dir, "m.json"))
            assertNotNull(loaded, "the saved model must load back")
            assertEquals(model.trees.size, loaded.trees.size, "round trip must preserve the tree count")
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun baseline_sample_store_write() {
        val dir = createTempDirectory("ml-perf-store").toFile()
        try {
            PredictionSampleStore.configure(dir)
            val n = 1000
            val ms = measureTimeMillis {
                repeat(n) { i ->
                    PredictionSampleStore.recordSchedule(
                        PredictionSampleStore.ScheduleSample(
                            ts = i.toLong(), roomId = (i % 3).toLong(),
                            hour = i % 24, dow = i % 7, isWeekend = 0,
                            hourHist = 0.4, weekdayHist = 0.3, weekendHist = 0.1,
                            hoursSinceLast = 24.0, totalCount = 5, wentLive = i % 2
                        )
                    )
                }
                PredictionSampleStore.flush()
            }
            println()
            println("=== SAMPLE STORE BASELINE ===")
            println("  record+flush " + n + " samples  ->  " + fmtMs(ms))
            val size = File(dir, "ml-schedule-samples.jsonl").length()
            println("  file size  ->  " + "%.1f".format(size / 1024.0) + " KB")
            assertTrue(size > 0, "the sample file must be written")
            assertTrue(PredictionSampleStore.scheduleCount() == n, "recorded samples must be retained")
        } finally {
            PredictionSampleStore.clear(deleteFiles = true)
            dir.deleteRecursively()
        }
    }
}
