package com.kyvislabs.esphome.gateway.nativeapi;

import com.kyvislabs.esphome.gateway.nativeapi.noise.NoiseFrameHelper;
import com.kyvislabs.esphome.gateway.nativeapi.proto.EntityMessageParser;
import com.kyvislabs.esphome.gateway.nativeapi.proto.MessageFramer;
import com.kyvislabs.esphome.gateway.nativeapi.proto.MessageFramer.RawMessage;
import com.kyvislabs.esphome.gateway.nativeapi.proto.MessageTypes;
import com.kyvislabs.esphome.gateway.nativeapi.proto.ProtobufReader;
import com.kyvislabs.esphome.gateway.nativeapi.proto.ProtobufWriter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

public class NativeApiConnection {

    private static final String CLIENT_INFO = "Ignition ESPHome Module";
    private static final int API_VERSION_MAJOR = 1;
    private static final int API_VERSION_MINOR = 10;
    private static final int HANDSHAKE_TIMEOUT_MS = 15_000;
    private static final long KEEPALIVE_INTERVAL_MS = 20_000;
    private static final long INITIAL_RECONNECT_DELAY_MS = 5_000;
    private static final long MAX_RECONNECT_DELAY_MS = 60_000;

    private static final List<String> METADATA_FIELDS = List.of(
            "icon", "uom", "min_value", "max_value", "step", "mode", "options", "assumed_state",
            "supported_modes", "supported_fan_modes", "supported_swing_modes", "supported_presets"
    );

    private final Logger logger = LoggerFactory.getLogger(getClass());

    private final String host;
    private final int port;
    private final byte[] psk;  // null for plaintext mode
    private final NativeApiConnectionListener listener;
    private final ScheduledExecutorService scheduler;

    private Socket socket;
    private InputStream inputStream;
    private OutputStream outputStream;
    private NoiseFrameHelper noiseHelper;
    private Thread readerThread;
    private ScheduledFuture<?> keepaliveFuture;

    private final AtomicBoolean connected = new AtomicBoolean(false);
    private final AtomicBoolean shutdownRequested = new AtomicBoolean(false);
    private long currentReconnectDelay = INITIAL_RECONNECT_DELAY_MS;

    // Maps native API key -> entity info for state correlation
    private final ConcurrentHashMap<Integer, EntityInfo> entityByKey = new ConcurrentHashMap<>();

    // Name used to derive object_id for entities without their own name (friendly_name, else device name)
    private volatile String deviceObjectIdName = "";

    private final AtomicLong receivedMessageCount = new AtomicLong(0);
    private final AtomicInteger lastReceivedMessageSize = new AtomicInteger(0);
    private final AtomicLong sentMessageCount = new AtomicLong(0);
    private final AtomicLong receivedByteCount = new AtomicLong(0);
    private final AtomicLong sentByteCount = new AtomicLong(0);

    public NativeApiConnection(String host, int port, byte[] psk, NativeApiConnectionListener listener) {
        this.host = host;
        this.port = port;
        this.psk = psk;
        this.listener = listener;
        this.scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "NativeApi-scheduler-" + host);
            t.setDaemon(true);
            return t;
        });
    }

    public void connect() {
        shutdownRequested.set(false);
        scheduler.execute(this::doConnect);
    }

    public void disconnect() {
        shutdownRequested.set(true);
        scheduler.execute(this::doDisconnect);
    }

    public void shutdown() {
        shutdownRequested.set(true);
        doDisconnect();
        scheduler.shutdownNow();
    }

    private void doConnect() {
        if (shutdownRequested.get()) {
            return;
        }

        try {
            logger.info("Connecting to {}:{}", host, port);

            socket = new Socket(host, port);
            socket.setTcpNoDelay(true);
            socket.setKeepAlive(true);
            socket.setSoTimeout(HANDSHAKE_TIMEOUT_MS);
            inputStream = socket.getInputStream();
            outputStream = socket.getOutputStream();

            // If PSK is configured, perform Noise encryption handshake first
            if (psk != null) {
                noiseHelper = new NoiseFrameHelper(inputStream, outputStream, psk);
                noiseHelper.performHandshake();
                logger.info("Noise encryption handshake complete with {}:{}", host, port);
            }

            // Perform API hello handshake (also sends DeviceInfoRequest)
            performHandshake();

            // Handshake complete — switch to blocking reads for the reader thread
            socket.setSoTimeout(0);

            connected.set(true);
            currentReconnectDelay = INITIAL_RECONNECT_DELAY_MS;

            // Start reader thread (will process DeviceInfoResponse, then request entities)
            readerThread = new Thread(this::readerLoop, "NativeApi-reader-" + host);
            readerThread.setDaemon(true);
            readerThread.start();

            // Start keepalive
            keepaliveFuture = scheduler.scheduleAtFixedRate(
                this::sendPing,
                KEEPALIVE_INTERVAL_MS,
                KEEPALIVE_INTERVAL_MS,
                TimeUnit.MILLISECONDS
            );

        } catch (SocketTimeoutException e) {
            logger.error("Handshake timed out connecting to {}:{} (no response within {}ms)", host, port, HANDSHAKE_TIMEOUT_MS);
            listener.onError("Handshake timed out — device may not have the api: component enabled, " +
                "or may require encryption", e);
            scheduleReconnect();
        } catch (Exception e) {
            logger.error("Failed to connect to {}:{}", host, port, e);
            listener.onError("Connection failed: " + e.getMessage(), e);
            scheduleReconnect();
        }
    }

    private RawMessage readFrame() throws IOException {
        if (noiseHelper != null) {
            return noiseHelper.readMessage();
        }
        return MessageFramer.readFrame(inputStream);
    }

    private RawMessage readExpectedMessage(int expectedType) throws IOException {
        while (true) {
            RawMessage msg = readFrame();
            receivedMessageCount.incrementAndGet();
            lastReceivedMessageSize.set(msg.payload().length);
            receivedByteCount.addAndGet(frameSize(msg));
            int type = msg.messageType();

            if (type == expectedType) {
                return msg;
            }

            // Handle protocol messages that can arrive at any time
            switch (type) {
                case MessageTypes.PING_REQUEST -> {
                    logger.debug("Received PingRequest during handshake, responding");
                    sendMessage(MessageTypes.PING_RESPONSE, new byte[0]);
                }
                case MessageTypes.PING_RESPONSE -> logger.debug("Received PingResponse during handshake, ignoring");
                case MessageTypes.DISCONNECT_REQUEST -> {
                    logger.debug("Received DisconnectRequest during handshake, responding");
                    sendMessage(MessageTypes.DISCONNECT_RESPONSE, new byte[0]);
                }
                case MessageTypes.DISCONNECT_RESPONSE ->
                    throw new IOException("Device disconnected during handshake");
                default ->
                    logger.debug("Ignoring unexpected message type {} while waiting for type {}", type, expectedType);
            }
        }
    }

    private void performHandshake() throws IOException {
        var writer = new ProtobufWriter();
        writer.writeStringField(1, CLIENT_INFO);
        writer.writeVarIntField(2, API_VERSION_MAJOR);
        writer.writeVarIntField(3, API_VERSION_MINOR);
        byte[] helloPayload = writer.toByteArray();
        logger.info("Sending HelloRequest + ConnectRequest + DeviceInfoRequest to {}:{}", host, port);

        if (noiseHelper != null) {
            // Encrypted: send as individual encrypted messages
            synchronized (this) {
                noiseHelper.writeMessage(MessageTypes.HELLO_REQUEST, helloPayload);
                noiseHelper.writeMessage(MessageTypes.CONNECT_REQUEST, new byte[0]);
                noiseHelper.writeMessage(MessageTypes.DEVICE_INFO_REQUEST, new byte[0]);
                sentMessageCount.addAndGet(3);
                sentByteCount.addAndGet(
                    noiseHelper.frameSize(MessageTypes.HELLO_REQUEST, helloPayload) +
                    noiseHelper.frameSize(MessageTypes.CONNECT_REQUEST, new byte[0]) +
                    noiseHelper.frameSize(MessageTypes.DEVICE_INFO_REQUEST, new byte[0]));
            }
        } else {
            // Plaintext: batch all frames in a single TCP write
            byte[] helloFrame = MessageFramer.buildFrame(MessageTypes.HELLO_REQUEST, helloPayload);
            byte[] connectFrame = MessageFramer.buildFrame(MessageTypes.CONNECT_REQUEST, new byte[0]);
            byte[] deviceInfoFrame = MessageFramer.buildFrame(MessageTypes.DEVICE_INFO_REQUEST, new byte[0]);
            byte[] batch = new byte[helloFrame.length + connectFrame.length + deviceInfoFrame.length];
            System.arraycopy(helloFrame, 0, batch, 0, helloFrame.length);
            System.arraycopy(connectFrame, 0, batch, helloFrame.length, connectFrame.length);
            System.arraycopy(deviceInfoFrame, 0, batch, helloFrame.length + connectFrame.length, deviceInfoFrame.length);
            synchronized (this) {
                outputStream.write(batch);
                outputStream.flush();
                sentMessageCount.addAndGet(3);
                sentByteCount.addAndGet(batch.length);
            }
        }

        // Read HelloResponse
        RawMessage helloResponse = readExpectedMessage(MessageTypes.HELLO_RESPONSE);
        var reader = new ProtobufReader(helloResponse.payload());
        String serverInfo = "";
        String serverName = "";
        while (reader.hasRemaining()) {
            int tag = reader.readTag();
            int field = reader.getFieldNumber(tag);
            int wire = reader.getWireType(tag);
            switch (field) {
                case 1 -> { /* api_version_major */ reader.readVarInt(); }
                case 2 -> { /* api_version_minor */ reader.readVarInt(); }
                case 3 -> serverInfo = reader.readString();
                case 4 -> serverName = reader.readString();
                default -> reader.skipField(wire);
            }
        }
        logger.info("Connected to {} ({})", serverName, serverInfo);
    }

    private void readerLoop() {
        try {
            while (connected.get() && !shutdownRequested.get()) {
                RawMessage msg = readFrame();
                handleMessage(msg);
            }
        } catch (IOException e) {
            if (!shutdownRequested.get()) {
                logger.warn("Connection lost to {}:{}: {}", host, port, e.getMessage());
                connected.set(false);
                listener.onDisconnected("Connection lost: " + e.getMessage());
                scheduleReconnect();
            }
        } catch (Exception e) {
            if (!shutdownRequested.get()) {
                logger.error("Unexpected error in reader loop", e);
                connected.set(false);
                listener.onDisconnected("Error: " + e.getMessage());
                scheduleReconnect();
            }
        }
    }

    private void handleMessage(RawMessage msg) throws IOException {
        long rxCount = receivedMessageCount.incrementAndGet();
        lastReceivedMessageSize.set(msg.payload().length);
        long rxBytes = receivedByteCount.addAndGet(frameSize(msg));
        listener.onMessageStats(rxCount, msg.payload().length, sentMessageCount.get(), rxBytes, sentByteCount.get());

        int type = msg.messageType();

        switch (type) {
            case MessageTypes.PING_REQUEST -> sendMessage(MessageTypes.PING_RESPONSE, new byte[0]);
            case MessageTypes.PING_RESPONSE -> { /* keepalive ack */ }
            case MessageTypes.CONNECT_RESPONSE -> { /* authentication ack */ }
            case MessageTypes.DISCONNECT_REQUEST -> {
                sendMessage(MessageTypes.DISCONNECT_RESPONSE, new byte[0]);
                connected.set(false);
                listener.onDisconnected("Device requested disconnect");
                if (!shutdownRequested.get()) {
                    scheduleReconnect();
                }
            }
            case MessageTypes.DISCONNECT_RESPONSE -> {
                connected.set(false);
                listener.onDisconnected("Disconnected");
            }
            case MessageTypes.DEVICE_INFO_RESPONSE -> {
                var deviceInfo = EntityMessageParser.parseDeviceInfo(msg.payload());
                String friendly = (String) deviceInfo.getOrDefault("friendly_name", "");
                deviceObjectIdName = friendly.isEmpty() ? (String) deviceInfo.getOrDefault("name", "") : friendly;
                listener.onConnected(deviceInfo);
                // Now request entity list
                sendMessage(MessageTypes.LIST_ENTITIES_REQUEST, new byte[0]);
            }
            case MessageTypes.LIST_ENTITIES_DONE_RESPONSE -> {
                listener.onEntitiesDiscoveryDone();
                // Subscribe to state updates
                sendMessage(MessageTypes.SUBSCRIBE_STATES_REQUEST, new byte[0]);
            }
            default -> {
                if (MessageTypes.isListEntitiesResponse(type)) {
                    handleListEntitiesResponse(type, msg.payload());
                } else if (MessageTypes.isStateResponse(type)) {
                    handleStateResponse(type, msg.payload());
                } else {
                    logger.trace("Ignoring message type {}", type);
                }
            }
        }
    }

    private void handleListEntitiesResponse(int messageType, byte[] payload) {
        var parsed = EntityMessageParser.parseListEntities(messageType, payload, deviceObjectIdName);
        if (parsed == null) {
            return;
        }

        int key = (int) parsed.getOrDefault("key", 0);
        String entityId = (String) parsed.getOrDefault("id", "");
        String domain = (String) parsed.getOrDefault("domain", "");
        String name = (String) parsed.getOrDefault("name", "");

        var info = new EntityInfo(key, entityId, domain, name, parsed);
        entityByKey.put(key, info);

        listener.onEntityDiscovered(info);
    }

    private void handleStateResponse(int messageType, byte[] payload) {
        var parsed = EntityMessageParser.parseStateResponse(messageType, payload);
        if (parsed == null) {
            return;
        }

        int key = parsed.containsKey("key") ? ((Number) parsed.get("key")).intValue() : 0;
        String domain = (String) parsed.get("domain");

        // Merge metadata from entity discovery (icon, uom, etc.)
        EntityInfo info = entityByKey.get(key);
        if (info != null) {
            // Carry over static metadata fields to the state update
            var metadata = info.metadata();
            for (String field : METADATA_FIELDS) {
                if (metadata.containsKey(field)) {
                    parsed.putIfAbsent(field, metadata.get(field));
                }
            }
            // Carry over id and name from discovery
            parsed.put("id", info.entityId());
            parsed.put("name", info.name());
        }

        listener.onStateUpdate(key, domain, parsed);
    }

    private void sendMessage(int messageType, byte[] payload) throws IOException {
        synchronized (this) {
            if (outputStream != null) {
                long txBytes;
                if (noiseHelper != null) {
                    noiseHelper.writeMessage(messageType, payload);
                    txBytes = sentByteCount.addAndGet(noiseHelper.frameSize(messageType, payload));
                } else {
                    byte[] frame = MessageFramer.buildFrame(messageType, payload);
                    outputStream.write(frame);
                    outputStream.flush();
                    txBytes = sentByteCount.addAndGet(frame.length);
                }
                long txCount = sentMessageCount.incrementAndGet();
                listener.onMessageStats(receivedMessageCount.get(), lastReceivedMessageSize.get(), txCount, receivedByteCount.get(), txBytes);
            }
        }
    }

    public void sendSwitchCommand(int key, boolean state) throws IOException {
        var writer = new ProtobufWriter();
        writer.writeFixed32Field(1, key);
        writer.writeBoolField(2, state);
        sendMessage(MessageTypes.SWITCH_COMMAND_REQUEST, writer.toByteArray());
    }

    public void sendButtonCommand(int key) throws IOException {
        var writer = new ProtobufWriter();
        writer.writeFixed32Field(1, key);
        sendMessage(MessageTypes.BUTTON_COMMAND_REQUEST, writer.toByteArray());
    }

    public void sendNumberCommand(int key, float state) throws IOException {
        var writer = new ProtobufWriter();
        writer.writeFixed32Field(1, key);
        writer.writeFloatField(2, state);
        sendMessage(MessageTypes.NUMBER_COMMAND_REQUEST, writer.toByteArray());
    }

    public void sendCoverCommand(int key, Float position, Float tilt, boolean stop) throws IOException {
        var writer = new ProtobufWriter();
        writer.writeFixed32Field(1, key);
        if (position != null) {
            writer.writeBoolField(4, true);  // has_position
            writer.writeFloatField(5, position);
        }
        if (tilt != null) {
            writer.writeBoolField(6, true);  // has_tilt
            writer.writeFloatField(7, tilt);
        }
        if (stop) {
            writer.writeBoolField(8, true);
        }
        sendMessage(MessageTypes.COVER_COMMAND_REQUEST, writer.toByteArray());
    }

    public void sendFanCommand(int key, Boolean state, Integer speedLevel, Boolean oscillating, Integer direction) throws IOException {
        var writer = new ProtobufWriter();
        writer.writeFixed32Field(1, key);
        if (state != null) {
            writer.writeBoolField(2, true);  // has_state
            writer.writeBoolField(3, state);
        }
        if (oscillating != null) {
            writer.writeBoolField(6, true);  // has_oscillating
            writer.writeBoolField(7, oscillating);
        }
        if (direction != null) {
            writer.writeBoolField(8, true);  // has_direction
            writer.writeVarIntField(9, direction);
        }
        if (speedLevel != null) {
            writer.writeBoolField(10, true);  // has_speed_level
            writer.writeVarIntField(11, speedLevel);
        }
        sendMessage(MessageTypes.FAN_COMMAND_REQUEST, writer.toByteArray());
    }

    public void sendLightCommand(int key, Boolean state, Float brightness, Float red, Float green, Float blue, String effect) throws IOException {
        var writer = new ProtobufWriter();
        writer.writeFixed32Field(1, key);
        if (state != null) {
            writer.writeBoolField(2, true);  // has_state
            writer.writeBoolField(3, state);
        }
        if (brightness != null) {
            writer.writeBoolField(4, true);  // has_brightness
            writer.writeFloatField(5, brightness);
        }
        if (red != null) {
            writer.writeBoolField(6, true);  // has_rgb
            writer.writeFloatField(7, red);
            writer.writeFloatField(8, green != null ? green : 0f);
            writer.writeFloatField(9, blue != null ? blue : 0f);
        }
        if (effect != null) {
            writer.writeBoolField(18, true);  // has_effect
            writer.writeStringField(19, effect);
        }
        sendMessage(MessageTypes.LIGHT_COMMAND_REQUEST, writer.toByteArray());
    }

    public void sendSelectCommand(int key, String state) throws IOException {
        var writer = new ProtobufWriter();
        writer.writeFixed32Field(1, key);
        writer.writeStringField(2, state);
        sendMessage(MessageTypes.SELECT_COMMAND_REQUEST, writer.toByteArray());
    }

    public void sendClimateCommand(int key, Integer mode, Float targetTemp, Integer fanMode, Integer swingMode) throws IOException {
        var writer = new ProtobufWriter();
        writer.writeFixed32Field(1, key);
        if (mode != null) {
            writer.writeBoolField(2, true);  // has_mode
            writer.writeVarIntField(3, mode);
        }
        if (targetTemp != null) {
            writer.writeBoolField(4, true);  // has_target_temperature
            writer.writeFloatField(5, targetTemp);
        }
        if (fanMode != null) {
            writer.writeBoolField(12, true);  // has_fan_mode
            writer.writeVarIntField(13, fanMode);
        }
        if (swingMode != null) {
            writer.writeBoolField(14, true);  // has_swing_mode
            writer.writeVarIntField(15, swingMode);
        }
        sendMessage(MessageTypes.CLIMATE_COMMAND_REQUEST, writer.toByteArray());
    }

    public void resetMessageStats() {
        receivedMessageCount.set(0);
        lastReceivedMessageSize.set(0);
        sentMessageCount.set(0);
        receivedByteCount.set(0);
        sentByteCount.set(0);
    }

    public void sendLockCommand(int key, int command) throws IOException {
        var writer = new ProtobufWriter();
        writer.writeFixed32Field(1, key);
        writer.writeVarIntField(2, command);
        sendMessage(MessageTypes.LOCK_COMMAND_REQUEST, writer.toByteArray());
    }

    private void sendPing() {
        try {
            sendMessage(MessageTypes.PING_REQUEST, new byte[0]);
        } catch (IOException e) {
            logger.warn("Failed to send ping to {}:{}", host, port, e);
        }
    }

    private void doDisconnect() {
        connected.set(false);

        if (keepaliveFuture != null) {
            keepaliveFuture.cancel(false);
            keepaliveFuture = null;
        }

        try {
            if (outputStream != null && socket != null && !socket.isClosed()) {
                sendMessage(MessageTypes.DISCONNECT_REQUEST, new byte[0]);
            }
        } catch (IOException ignored) {
        }

        closeSocket();

        if (readerThread != null) {
            readerThread.interrupt();
            readerThread = null;
        }
    }

    private void closeSocket() {
        try {
            if (socket != null && !socket.isClosed()) {
                // Send TCP RST instead of FIN so the device immediately frees
                // the connection slot. Without this, the device keeps the
                // half-open connection until its own keepalive timer expires,
                // which can fill all available connection slots after repeated retries.
                socket.setSoLinger(true, 0);
                socket.close();
            }
        } catch (IOException ignored) {
        }
        socket = null;
        inputStream = null;
        outputStream = null;
        noiseHelper = null;
    }

    private int frameSize(RawMessage msg) {
        if (noiseHelper != null) {
            return noiseHelper.frameSize(msg.messageType(), msg.payload());
        }
        return 1 + varintSize(msg.payload().length) + varintSize(msg.messageType()) + msg.payload().length;
    }

    private static int varintSize(int value) {
        int size = 1;
        while ((value & ~0x7F) != 0) {
            size++;
            value >>>= 7;
        }
        return size;
    }

    private void scheduleReconnect() {
        if (shutdownRequested.get()) {
            return;
        }

        // Clean up current connection
        if (keepaliveFuture != null) {
            keepaliveFuture.cancel(false);
            keepaliveFuture = null;
        }
        closeSocket();
        entityByKey.clear();
        receivedMessageCount.set(0);
        lastReceivedMessageSize.set(0);
        sentMessageCount.set(0);
        receivedByteCount.set(0);
        sentByteCount.set(0);

        logger.info("Scheduling reconnect to {}:{} in {}ms", host, port, currentReconnectDelay);

        scheduler.schedule(this::doConnect, currentReconnectDelay, TimeUnit.MILLISECONDS);

        // Exponential backoff
        currentReconnectDelay = Math.min(currentReconnectDelay * 2, MAX_RECONNECT_DELAY_MS);
    }
}
