/*
 * Copyright (C) 2026 0cwa
 *
 * SPDX-License-Identifier: GPL-3.0-or-later OR MIT
 *
 * This file is part of the public IPC interface of Offline Translator and is
 * dual-licensed so that independently licensed apps can bind to the service.
 * You may use it under the terms of the GNU General Public License, version 3
 * or (at your option) any later version, or under the MIT License below.
 *
 * Permission is hereby granted, free of charge, to any person obtaining a copy
 * of this software and associated documentation files (the "Software"), to deal
 * in the Software without restriction, including without limitation the rights
 * to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
 * copies of the Software, and to permit persons to whom the Software is
 * furnished to do so, subject to the following conditions:
 *
 * The above copyright notice and this permission notice shall be included in
 * all copies or substantial portions of the Software.
 *
 * THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
 * IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
 * FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
 * AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
 * LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
 * OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
 * SOFTWARE.
 */
///////////////////////////////////////////////////////////////////////////////
// THIS FILE IS IMMUTABLE. DO NOT EDIT IN ANY CASE.                          //
///////////////////////////////////////////////////////////////////////////////

// This file is a snapshot of an AIDL file. Do not edit it manually. There are
// two cases:
// 1). this is a frozen version file - do not edit this in any case.
// 2). this is a 'current' file. If you make a backwards compatible change to
//     the interface (from the latest frozen version), the build system will
//     prompt you to update this file with `m <name>-update-api`.
//
// You must not make a backward incompatible change to any AIDL file built
// with the aidl_interface module type with versions property set. The module
// type is used to build AIDL files in a way that they can be used across
// independently updatable components of the system. If a device is shipped
// with such a backward incompatible change, it has a high risk of breaking
// later when a module using the interface is updated, e.g., Mainline modules.

package org.collie.translation.ipc.v1;
interface TranslationContract {
  const int STATUS_UNSPECIFIED = 0;
  const int STATUS_OK = 1;
  const int STATUS_ACCEPTED = 2;
  const int STATUS_NOT_AUTHORIZED = 10;
  const int STATUS_GRANT_REQUIRED = 11;
  const int STATUS_GRANT_REVOKED = 12;
  const int STATUS_PROTOCOL_MISMATCH = 13;
  const int STATUS_SESSION_INVALID = 14;
  const int STATUS_TOO_MANY_SESSIONS = 15;
  const int STATUS_INVALID_INPUT = 30;
  const int STATUS_INPUT_TOO_LARGE = 31;
  const int STATUS_UNSUPPORTED_ROUTE = 32;
  const int STATUS_ROUTE_NEEDS_SETUP = 33;
  const int STATUS_ROUTE_UNAVAILABLE = 34;
  const int STATUS_DUPLICATE_REQUEST = 35;
  const int STATUS_NOT_FOUND = 36;
  const int STATUS_BUSY = 50;
  const int STATUS_RATE_LIMITED = 51;
  const int STATUS_CANCELLED = 52;
  const int STATUS_TIMEOUT = 53;
  const int STATUS_OUTPUT_TOO_LARGE = 54;
  const int STATUS_ENGINE_UNAVAILABLE = 55;
  const int STATUS_INTERNAL_ERROR = 56;
  const int READINESS_UNSPECIFIED = 0;
  const int READINESS_READY = 1;
  const int READINESS_NEEDS_SETUP = 2;
  const int READINESS_UNAVAILABLE = 3;
  const int DETECTION_NONE = 0;
  const int DETECTION_FIXED_SOURCE = 1;
  const int FLAG_SUPPORTS_PAIR_SETUP_INTENT = 1;
  const int REASON_UNSPECIFIED = 0;
  const int REASON_ROUTES_CHANGED = 1;
  const int REASON_GRANT_REVOKED = 2;
  const int REASON_POLICY_CHANGED = 3;
  const int REASON_ENGINE_UNAVAILABLE = 4;
  const int MAX_ROUTES = 512;
  const int MAX_INPUT_UTF16 = 8192;
  const int MAX_INPUT_UTF8 = 32768;
  const int MAX_OUTPUT_UTF16 = 32768;
  const int MAX_OUTPUT_UTF8 = 131072;
  const int MAX_OUTSTANDING_PER_CALLER_CEILING = 4;
  const int MAX_SESSIONS_PER_CALLER = 2;
}
