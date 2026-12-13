// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package smoke;

import java.util.concurrent.CountDownLatch;

final class ParallelLatch {
    static final CountDownLatch BOTH_INSIDE = new CountDownLatch(2);

    private ParallelLatch() {
    }
}
