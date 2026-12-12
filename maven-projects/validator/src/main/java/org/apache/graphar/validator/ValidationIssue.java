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

import java.net.URI;

/** One located dataset violation. The code is stable for use by callers. */
public final class ValidationIssue {
    public enum Code {
        METADATA,
        MISSING_FILE,
        UNEXPECTED_FILE,
        INVALID_COUNT,
        INVALID_OFFSET,
        INVALID_ENDPOINT,
        INVALID_VERTEX_INDEX,
        ROW_COUNT,
        COLUMN_TYPE,
        UNREADABLE
    }

    private final Code code;
    private final URI uri;
    private final String message;

    ValidationIssue(Code code, URI uri, String message) {
        this.code = code;
        this.uri = uri;
        this.message = message;
    }

    public Code code() {
        return code;
    }

    public URI uri() {
        return uri;
    }

    public String message() {
        return message;
    }

    @Override
    public String toString() {
        return code + " at " + uri + ": " + message;
    }
}
