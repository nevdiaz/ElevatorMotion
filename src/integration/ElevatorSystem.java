
package integration;

import T01DoorAssembly.DoorManager;
import T01DoorAssembly.DoorTwin;
import T01DoorAssembly.DoorBus;
import Utilities.Message;
import Utilities.Topics;
import api.CabinSnapshot;
import gui.CabinView;
import manager.SimulationManager;
import bus.BusSource;
import bus.BusMessageDispatcher;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

public final class ElevatorSystem {

    public static final int CARS = 4;

    private final List<CabinView> views;
    private final List<SimulationManager> managers;
    private final List<DoorTwin> doors = new ArrayList<>();
    private final List<DoorManager> doorManagers = new ArrayList<>();
    private final List<DoorView> doorViews = new ArrayList<>();
    private final List<DoorBusWorker> doorConnections = new ArrayList<>();

    private final BusSource bus;

    public ElevatorSystem(
            List<CabinView> views,
            List<SimulationManager> managers,
            BusSource bus) {

        this.views = views;
        this.managers = managers;
        this.bus = bus;
    }

    /**
     * Creates and starts one Team 01 door for each existing elevator.
     * Does not create new elevator cars or simulation threads.
     */
    public void startDoors() throws Exception {

        for (int carId = 1; carId <= CARS; carId++) {

            DoorTwin twin = new DoorTwin(carId);

            DoorManager manager = new DoorManager(
                    twin,
                    carId,
                    DoorManager.DEFAULT_HOLD_SEC
            );

            BusMessageDispatcher connection = bus.open();

            DoorBusWorker worker = new DoorBusWorker(
                    manager,
                    connection,
                    carId
            );

            doors.add(twin);
            doorManagers.add(manager);
            doorConnections.add(worker);
            doorViews.add(createDoorView(twin));

            manager.start();
            worker.start();
        }
    }

    public List<CabinView> views() {
        return views;
    }

    public List<DoorView> doors() {
        return doorViews;
    }

    public void setTimeScale(double scale) {
        managers.forEach(manager -> manager.setTimeScale(scale));
    }

    public void stop() {
        doorConnections.forEach(DoorBusWorker::stop);
        doorManagers.forEach(DoorManager::stop);
        doors.forEach(DoorTwin::stop);
    }

    private static DoorView createDoorView(DoorTwin twin) {
        return new DoorView() {

            @Override
            public double position() {
                return twin.getPosition();
            }

            @Override
            public boolean blocked() {
                return twin.hasObstruction();
            }

            @Override
            public boolean overweight() {
                return false;
            }

            @Override
            public void setBlocked(boolean blocked) {
                twin.placeObjectInDoorway(blocked);
            }

            @Override
            public void setOverweight(boolean overweight) {
                // Team 01's current DoorTwin does not implement a load sensor.
            }

            @Override
            public boolean overweightSupported() {
                return false;
            }
        };
    }

    /**
     * Connects a Team 01 DoorManager to an existing bus dispatcher.
     */
    private static class DoorBusWorker {

        private static final long POLL_MS = 20;

        private final DoorManager manager;
        private final BusMessageDispatcher connection;
        private final int carId;

        private Thread poller;
        private volatile boolean running;

        DoorBusWorker(
                DoorManager manager,
                BusMessageDispatcher connection,
                int carId) {

            this.manager = manager;
            this.connection = connection;
            this.carId = carId;
        }

        void start() {
            connection.subscribe(Topics.DOOR_COMMAND, carId);

            manager.attach(new DoorBus.Link() {
                @Override
                public void send(Message message) {
                    connection.publish(message);
                }
            });

            running = true;

            poller = new Thread(this::pollLoop, "DoorBus-" + carId);
            poller.setDaemon(true);
            poller.start();
        }

        private void pollLoop() {
            while (running) {
                Optional<Message> message =
                        connection.get(Topics.DOOR_COMMAND, carId);

                message.ifPresent(manager::onMessage);

                try {
                    Thread.sleep(POLL_MS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        }

        void stop() {
            running = false;

            manager.detach();
            connection.unsubscribe(Topics.DOOR_COMMAND, carId);

            if (poller != null) {
                poller.interrupt();
            }
        }
    }
}
