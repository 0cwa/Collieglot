/*
 * Copyright (C) 2026 0cwa
 *
 * SPDX-License-Identifier: GPL-3.0-or-later OR MIT
 *
 * This file is part of the public IPC interface of Collieglot and is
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

package org.collie.translation.ipc.v2;

import org.collie.translation.ipc.v1.ITranslationCallback;
import org.collie.translation.ipc.v1.SessionOpenResult;
import org.collie.translation.ipc.v1.SubmitAck;
import org.collie.translation.ipc.v2.CapabilitySnapshotV2;
import org.collie.translation.ipc.v2.TranslationRequestV2;

interface ITranslationProviderV2 {
    CapabilitySnapshotV2 getCapabilities(int clientProtocolVersion);
    SessionOpenResult openSession(@nullable ITranslationCallback callback, int clientProtocolVersion);
    SubmitAck submitTranslation(in TranslationRequestV2 request);
    int cancelRequest(String sessionToken, String requestToken);
    void closeSession(String sessionToken);
}
