/*
 * Licensed to the Apache Software Foundation (ASF) under one
 * or more contributor license agreements.  See the NOTICE file
 * distributed with this work for additional information
 * regarding copyright ownership.  The ASF licenses this file
 * to you under the Apache License, Version 2.0 (the
 * "License"); you may not use this file except in compliance
 * with the License.  You may obtain a copy of the License at
 *
 *   http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing,
 * software distributed under the License is distributed on an
 * "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
 * KIND, either express or implied.  See the License for the
 * specific language governing permissions and limitations
 * under the License.
 */

package org.apache.comet.rules

import scala.jdk.CollectionConverters._
import scala.util.control.ControlThrowable

import org.apache.spark.sql.{CometTestBase, DataFrame, Row}
import org.apache.spark.sql.execution.SparkPlan
import org.apache.spark.sql.internal.SQLConf
import org.apache.spark.sql.types.{ArrayType, DataType, StringType, StructField, StructType}

import org.apache.comet.CometConf

/**
 * EXPERIMENT ONLY (not for merge), for https://github.com/apache/datafusion-comet/issues/6906 and
 * https://github.com/apache/datafusion-comet/pull/7566. The aggregate grouping guard on this
 * branch is reverted to top-level only. Each case logs whether the aggregate or join ran in Comet
 * and whether its rows match Spark. Search the CI log for `EXP6906`.
 */
class CometAggregateCollationSuite extends CometTestBase {

  private val lcase = StringType("UTF8_LCASE")

  // Every letter in both cases, so rows that are equal under UTF8_LCASE but differ in bytes are
  // very likely to be split across partitions if anything hashes or compares raw bytes.
  private val leftWords: Seq[String] =
    (('a' to 'z') ++ ('A' to 'Z')).flatMap(c => Seq(s"$c", s"$c")).map(_.toString)
  private val rightWords: Seq[String] = ('A' to 'Z').map(_.toString) ++ Seq("zz", "ZZ")

  private val keyTypes: Seq[(String, DataType, String => Any)] = Seq(
    ("string", lcase, (w: String) => w),
    ("struct", StructType(Seq(StructField("s", lcase))), (w: String) => Row(w)),
    ("array", ArrayType(lcase), (w: String) => Seq(w)))

  private val configSets: Seq[(String, Seq[(String, String)])] = Seq(
    "default" -> Seq.empty,
    "allConvert" -> Seq(
      CometConf.COMET_SPARK_TO_ARROW_ENABLED.key -> "true",
      "spark.comet.convert.inMemoryCache.enabled" -> "true",
      "spark.comet.convert.rdd.enabled" -> "true",
      "spark.comet.convert.parquet.enabled" -> "true",
      "spark.comet.convert.shuffleInput.enabled" -> "true",
      "spark.comet.convert.broadcastBuildSide.enabled" -> "true",
      "spark.comet.shuffle.native.partitioning.hash.nested.enabled" -> "true"))

  private val noBroadcast = Seq(
    SQLConf.AUTO_BROADCASTJOIN_THRESHOLD.key -> "-1",
    SQLConf.ADAPTIVE_AUTO_BROADCASTJOIN_THRESHOLD.key -> "-1")

  // scalastyle:off println
  private def log(s: String): Unit = println(s)
  // scalastyle:on println

  private def isOperator(n: String): Boolean =
    n.contains("HashAggregate") || n.contains("SortAggregate") ||
      n.contains("ObjectHashAggregate") || n.contains("Join")

  private def operatorCounts(plan: SparkPlan): (Seq[String], Seq[String]) = {
    val names = stripAQEPlan(plan).collect { case p => p.nodeName }.filter(isOperator)
    names.partition(_.startsWith("Comet"))
  }

  private def rowsOf(df: DataFrame): Seq[String] = df.collect().map(_.toString).toSeq.sorted

  private def guarded(name: String)(body: => Unit): Unit = {
    try body
    catch {
      case e: ControlThrowable => throw e
      case e: Throwable =>
        log(s"EXP6906 case=$name error=${e.getClass.getName}: ${e.getMessage}")
    }
  }

  private val printedPlanFor = scala.collection.mutable.Set.empty[String]

  private def runCase(name: String, confs: Seq[(String, String)])(df: () => DataFrame): Unit =
    guarded(name) {
      spark.catalog.clearCache()
      val expected = withSQLConf((CometConf.COMET_ENABLED.key -> "false") +: confs: _*) {
        rowsOf(df())
      }
      spark.catalog.clearCache()
      withSQLConf(confs: _*) {
        val result = df()
        val actual = rowsOf(result)
        val plan = result.queryExecution.executedPlan
        val (comet, sparkOps) = operatorCounts(plan)
        val matches = expected == actual
        log(
          s"EXP6906 case=$name operatorInComet=${comet.nonEmpty} match=$matches " +
            s"cometOps=${comet.mkString("[", ",", "]")} " +
            s"sparkOps=${sparkOps.mkString("[", ",", "]")} " +
            s"expectedRows=${expected.size} actualRows=${actual.size}")
        val typeKey = name.split("/").head
        if (comet.nonEmpty || !matches || printedPlanFor.add(typeKey)) {
          log(s"EXP6906-PLAN case=$name\n$plan")
        }
        if (!matches) {
          log(
            s"EXP6906-DIFF case=$name expected=${expected.diff(actual)} " +
              s"actual=${actual.diff(expected)}")
        }
      }
      spark.catalog.clearCache()
    }

  test("EXP6906 nested collated keys: aggregate and join reachability") {
    log(
      "EXP6906 comet confs: " +
        spark.conf.getAll.filter(_._1.startsWith("spark.comet")).toSeq.sorted.mkString(", "))
    for ((typeName, keyType, wrap) <- keyTypes) guarded(s"$typeName/setup") {
      val schema = StructType(Seq(StructField("k", keyType), StructField("v", StringType)))
      def frame(words: Seq[String]): DataFrame =
        spark.createDataFrame(
          words.zipWithIndex.map { case (w, i) => Row(wrap(w), s"v$i") }.asJava,
          schema)
      withTable("exp_l", "exp_r") {
        val sources: Seq[(String, () => DataFrame, () => DataFrame)] =
          Seq(("local", () => frame(leftWords), () => frame(rightWords))) ++ {
            var ok = false
            guarded(s"$typeName/parquetSetup") {
              withSQLConf(CometConf.COMET_ENABLED.key -> "false") {
                frame(leftWords).write.format("parquet").saveAsTable("exp_l")
                frame(rightWords).write.format("parquet").saveAsTable("exp_r")
              }
              ok = true
            }
            if (ok) {
              Seq(
                ("parquet", () => spark.table("exp_l"), () => spark.table("exp_r")),
                (
                  "cachedSorted",
                  () => spark.table("exp_l").orderBy("k").cache(),
                  () => spark.table("exp_r").orderBy("k").cache()))
            } else {
              Seq.empty
            }
          }
        for ((srcName, l, r) <- sources; (confName, confs) <- configSets) {
          val prefix = s"$typeName/$srcName/$confName"
          runCase(s"$prefix/agg", confs)(() => l().groupBy("k").count())
          runCase(s"$prefix/aggDistinct", confs)(() => l().select("k").distinct())
          runCase(s"$prefix/joinBroadcast", confs)(() =>
            l().as("a").join(r().as("b").hint("broadcast"), "k").select("a.v", "b.v"))
          runCase(s"$prefix/joinShuffleHash", confs ++ noBroadcast)(() =>
            l().as("a").join(r().as("b").hint("shuffle_hash"), "k").select("a.v", "b.v"))
          runCase(s"$prefix/joinSortMerge", confs ++ noBroadcast)(() =>
            l().as("a").join(r().as("b").hint("merge"), "k").select("a.v", "b.v"))
        }
      }
    }
  }
}
