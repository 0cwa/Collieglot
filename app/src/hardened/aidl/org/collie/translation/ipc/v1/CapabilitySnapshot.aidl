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

package org.collie.translation.ipc.v1;

import org.collie.translation.ipc.v1.RouteCapability;

parcelable CapabilitySnapshot {
    int statusCode = 0;
    int protocolVersion = 0;
    int minSupportedClientVersion = 0;
    long capabilityEpoch = 0;
    long grantEpoch = 0;
    int providerFlags = 0;
    int maxInputUtf16 = 0;
    int maxInputUtf8 = 0;
    int maxOutputUtf16 = 0;
    int maxOutputUtf8 = 0;
    int maxOutstandingPerCaller = 0;
    @nullable List<RouteCapability> routes;
}
