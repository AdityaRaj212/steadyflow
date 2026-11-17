package dev.adityaraj.steadyflow.webhook.event;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.ByteArrayInputStream;
import java.io.InputStream;

import org.junit.jupiter.api.Test;

class BoundedBodyTest {

    private static final int MAX = 1024;

    @Test
    void readsABodyAtTheLimit() throws Exception {
        byte[] body = new byte[MAX];
        assertThat(BoundedBody.read(new ByteArrayInputStream(body), MAX, MAX)).hasSize(MAX);
    }

    @Test
    void rejectsABodyOneByteOverTheLimitEvenWithoutAContentLength() {
        InputStream in = new ByteArrayInputStream(new byte[MAX + 1]);
        assertThatThrownBy(() -> BoundedBody.read(in, -1, MAX)).isInstanceOf(PayloadTooLargeException.class);
    }

    @Test
    void rejectsADeclaredLengthOverTheLimitWithoutReading() {
        InputStream unreadable = new InputStream() {
            @Override
            public int read() {
                throw new AssertionError("must not read the body");
            }
        };
        assertThatThrownBy(() -> BoundedBody.read(unreadable, MAX + 1, MAX)).isInstanceOf(PayloadTooLargeException.class);
    }

    @Test
    void neverReadsMoreThanOneByteBeyondTheLimit() throws Exception {
        CountingStream in = new CountingStream(10 * MAX);
        assertThatThrownBy(() -> BoundedBody.read(in, -1, MAX)).isInstanceOf(PayloadTooLargeException.class);
        assertThat(in.read).isLessThanOrEqualTo(MAX + 1);
    }

    private static final class CountingStream extends InputStream {
        private final int size;
        private int read;

        CountingStream(int size) {
            this.size = size;
        }

        @Override
        public int read() {
            if (read >= size) {
                return -1;
            }
            read++;
            return 0;
        }
    }
}
