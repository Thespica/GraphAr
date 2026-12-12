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

import org.apache.graphar.graph.GraphReader;
import org.apache.spark.sql.SparkSession;

/** Run on the Spark module's classpath, separate from the pure Java consumer. */
public final class SparkCheck {
    public static void main(String[] args) {
        SparkSession spark = SparkSession.builder().appName("GraphAr interoperability")
                .master("local[2]").config("spark.ui.enabled", "false")
                .config("spark.sql.shuffle.partitions", "2").getOrCreate();
        try {
            spark.sparkContext().setLogLevel("WARN");
            var graph = GraphReader.read(args[0], spark);
            var vertices = graph._1().apply("person");
            if (vertices.count() != 903 || vertices.filter("id = 933 AND firstName = 'Mahinda'").count() != 1) {
                throw new AssertionError("Unexpected vertex count or properties");
            }
            var layouts = graph._2().apply(new scala.Tuple3<>("person", "knows", "person"));
            if (layouts.size() != 3) {
                throw new AssertionError("Expected three layouts");
            }
            var it = layouts.iterator();
            while (it.hasNext()) {
                var layout = it.next();
                var edges = layout._2();
                if (edges.count() != 6626 || edges.filter("_graphArSrcIndex = 297").count() != 53) {
                    throw new AssertionError("Mismatched edges for " + layout._1());
                }
                System.out.println("Verified " + layout._1());
            }
        } finally {
            spark.stop();
        }
    }
}
