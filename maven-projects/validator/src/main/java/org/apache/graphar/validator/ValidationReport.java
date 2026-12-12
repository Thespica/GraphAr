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

package org.apache.graphar.validator;

import java.util.List;

/** Immutable results of one validation pass. */
public final class ValidationReport {
    private final List<ValidationIssue> issues;
    private final boolean truncated;

    ValidationReport(List<ValidationIssue> issues, boolean truncated) {
        this.issues = List.copyOf(issues);
        this.truncated = truncated;
    }

    public boolean isValid() {
        return issues.isEmpty();
    }

    public List<ValidationIssue> issues() {
        return issues;
    }
    /** Whether the validator stopped early after reaching its issue limit. */
    public boolean truncated() {
        return truncated;
    }
}
