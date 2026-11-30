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
interface ITranslationProvider {
  org.collie.translation.ipc.v1.CapabilitySnapshot getCapabilities(int clientProtocolVersion);
  org.collie.translation.ipc.v1.SessionOpenResult openSession(@nullable org.collie.translation.ipc.v1.ITranslationCallback callback, int clientProtocolVersion);
  org.collie.translation.ipc.v1.SubmitAck submitTranslation(in org.collie.translation.ipc.v1.TranslationRequest request);
  int cancelRequest(String sessionToken, String requestToken);
  void closeSession(String sessionToken);
}
