package dev.crosscurrent.protocol;

import dev.crosscurrent.secure.SecureConnection;
import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.Closeable;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * One connection between two machines. Both sides can send messages and ask questions. Messages arrive in the
 * order they were sent. It's always encrypted, and both sides have the same cluster key.
 */
public final class Link implements Closeable {
    /** What to do with what the other side sends. These run on the connection's own thread, so they have to be quick. */
    public interface Handler {
        void message(Link link, Message message);

        /** A question. The answer can come later. */
        default CompletableFuture<? extends Message> asked(Link link, Message question) {
            return CompletableFuture.failedFuture(new IOException("Nobody answers " + question.getClass().getSimpleName()));
        }

        default void closed(Link link) {}
    }

    private static final byte MESSAGE = 0;
    private static final byte QUESTION = 1;
    private static final byte ANSWER = 2;
    private static final byte NO_ANSWER = 3;
    private static final byte STILL_HERE = 4;
    private static final int BIGGEST = 1 << 26;
    /** When this much is waiting to be sent, the other side must be frozen. */
    private static final long MOST_WAITING = 1L << 28;
    private static final int STILL_HERE_MILLIS = 2_000;
    private static final int SILENCE_MILLIS = 10_000;

    private record Frame(byte type, int number, byte[] data) {}

    private static final Frame END = new Frame(MESSAGE, 0, null);

    private final SecureConnection connection;
    private final Handler handler;
    private final Message.Hello other;
    private final DataInputStream in;
    private final DataOutputStream out;
    private final LinkedBlockingQueue<Frame> outgoing = new LinkedBlockingQueue<>();
    private final AtomicLong waitingBytes = new AtomicLong();
    private final Map<Integer, CompletableFuture<Message>> questions = new ConcurrentHashMap<>();
    private final AtomicInteger nextQuestion = new AtomicInteger();
    private final AtomicLong bytes = new AtomicLong();
    private volatile boolean closed;

    private Link(SecureConnection connection, DataInputStream in, DataOutputStream out, Message.Hello other, Handler handler) {
        this.connection = connection;
        this.in = in;
        this.out = out;
        this.other = other;
        this.handler = handler;
    }

    /** Says hello and waits for the other side to do the same. Nothing arrives before start(). */
    public static Link open(SecureConnection connection, Message.Hello me, Handler handler) throws IOException {
        try {
            connection.silence(SILENCE_MILLIS);
            DataInputStream in = new DataInputStream(new BufferedInputStream(connection.in(), 1 << 16));
            DataOutputStream out = new DataOutputStream(new BufferedOutputStream(connection.out(), 1 << 16));
            // The format goes first and always looks the same, so it can be read even if everything else changed.
            byte[] hello = Codec.write(me);
            out.writeLong(me.format());
            out.writeInt(hello.length);
            out.write(hello);
            out.flush();
            long format = in.readLong();
            if (format != me.format()) throw new IOException("has a different version of CrossCurrent");
            if (!(Codec.read(ByteBuffer.wrap(read(in, 1 << 16))) instanceof Message.Hello other)) throw new IOException("didn't say hello");
            return new Link(connection, in, out, other, handler);
        } catch (IOException | RuntimeException e) {
            connection.close();
            throw e;
        }
    }

    public Link start() {
        String name = other.name();
        Thread.ofPlatform().daemon().name("from " + name).start(this::receive);
        Thread.ofPlatform().daemon().name("to " + name).start(this::sendAll);
        return this;
    }

    /** Who's on the other side. */
    public Message.Hello other() {
        return other;
    }

    /** The other side's address. */
    public String otherHost() {
        return connection.otherHost();
    }

    /** Whether the other side is on this computer too. */
    public boolean isHere() {
        return connection.isHere();
    }

    public boolean isOpen() {
        return !closed;
    }

    /** Everything sent and received so far. */
    public long bytes() {
        return bytes.get();
    }

    public void send(Message message) {
        put(new Frame(MESSAGE, 0, Codec.write(message)));
    }

    /** The answer, or an IOException if the connection ends first. */
    public CompletableFuture<Message> ask(Message question) {
        CompletableFuture<Message> answer = new CompletableFuture<>();
        int number = nextQuestion.incrementAndGet();
        questions.put(number, answer);
        put(new Frame(QUESTION, number, Codec.write(question)));
        // It may have closed just before the question was added, and then nobody would answer.
        if (closed) failQuestions();
        return answer;
    }

    /** For questions that are answered with Answer. */
    public CompletableFuture<Boolean> askOk(Message question) {
        return ask(question).thenApply(a -> a instanceof Message.Answer yes && yes.ok());
    }

    private void put(Frame frame) {
        if (closed) return;
        if (waitingBytes.addAndGet(frame.data.length) > MOST_WAITING) {
            close();
            return;
        }
        outgoing.add(frame);
    }

    private void sendAll() {
        try {
            while (!closed) {
                Frame frame = outgoing.poll();
                if (frame == null) {
                    out.flush(); // Only when there's nothing more, so many small messages go out together.
                    frame = outgoing.poll(STILL_HERE_MILLIS, TimeUnit.MILLISECONDS);
                    if (frame == null) frame = new Frame(STILL_HERE, 0, new byte[0]);
                }
                if (frame == END) break;
                out.writeByte(frame.type);
                out.writeInt(frame.number);
                out.writeInt(frame.data.length);
                out.write(frame.data);
                waitingBytes.addAndGet(-frame.data.length);
                bytes.addAndGet(frame.data.length + 9);
            }
        } catch (IOException | InterruptedException e) {
            // It's gone. The other thread notices too.
        } finally {
            close();
        }
    }

    private void receive() {
        try {
            while (!closed) {
                byte type = in.readByte();
                int number = in.readInt();
                byte[] data = read(in, BIGGEST);
                bytes.addAndGet(data.length + 9);
                switch (type) {
                    case MESSAGE -> handler.message(this, Codec.read(ByteBuffer.wrap(data)));
                    case QUESTION -> answer(number, Codec.read(ByteBuffer.wrap(data)));
                    case ANSWER, NO_ANSWER -> {
                        CompletableFuture<Message> question = questions.remove(number);
                        if (question == null) break;
                        if (type == ANSWER) question.complete(Codec.read(ByteBuffer.wrap(data)));
                        else question.completeExceptionally(new IOException(other.name() + " couldn't answer"));
                    }
                    case STILL_HERE -> {}
                    default -> throw new IOException("Unknown frame " + type);
                }
            }
        } catch (IOException e) {
            // It's gone, or it went silent.
        } catch (RuntimeException e) {
            System.err.println("Bad message from " + other.name() + ": " + e);
            e.printStackTrace();
        } finally {
            close();
            failQuestions();
            handler.closed(this);
        }
    }

    private void answer(int number, Message question) {
        CompletableFuture<? extends Message> answer;
        try {
            answer = handler.asked(this, question);
        } catch (RuntimeException e) {
            answer = CompletableFuture.failedFuture(e);
        }
        answer.whenComplete((message, error) -> {
            if (error != null) System.err.println("Couldn't answer " + question.getClass().getSimpleName() + " from " + other.name() + ": " + error);
            put(error == null ? new Frame(ANSWER, number, Codec.write(message)) : new Frame(NO_ANSWER, number, new byte[0]));
        });
    }

    private void failQuestions() {
        for (Integer number : questions.keySet()) {
            CompletableFuture<Message> question = questions.remove(number);
            if (question != null) question.completeExceptionally(new IOException("Lost the connection to " + other.name()));
        }
    }

    private static byte[] read(DataInputStream in, int most) throws IOException {
        int length = in.readInt();
        if (length < 0 || length > most) throw new IOException("Bad length " + length);
        byte[] data = new byte[length];
        in.readFully(data);
        return data;
    }

    @Override
    public void close() {
        closed = true;
        outgoing.add(END);
        try {
            connection.close();
        } catch (IOException e) {
            // Already closed.
        }
    }
}
