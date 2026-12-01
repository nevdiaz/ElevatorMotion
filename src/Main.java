
import T03ControlCenter.*;
import Utilities.Message;
import Utilities.Topics;
import api.Direction;
import api.ShaftSpec;
import assembly.CabinAssembly;
import assembly.CabinRunner;
import bus.BusCodes;
import bus.BusMessageDispatcher;
import bus.BusSource;
import commandcenter.CommandCenterView;
import gui.CabinView;
import harness.EveryTwoHarness;
import harness.LeverStopHarness;
import harness.NudgeHarness;
import harness.TopAndBottomHarness;
import integration.ElevatorSystem;
import integration.IntegratedDisplay;
import integration.PassengerPanels;
import javafx.application.Application;
import javafx.scene.layout.VBox;
import javafx.stage.Stage;
import manager.FloorSequencer;
import manager.SimulationManager;
import sim.MotionEngine;
import commandcenter.Manager;
import commandcenter.SoftwareBusManager;
import java.util.ArrayList;
import java.util.List;

public class Main extends Application {

    private static final int[][] DEMO_ROUTES = {
            {2, 10, 4, 1},
            {5, 1, 8},
            {10, 3},
            {7, 2, 9}
    };

    private enum Mode {
        DEMO,
        ROUTE_HARNESS,
        TOP_BOTTOM_HARNESS,
        NUDGE_HARNESS,
        LEVER_TOP_HARNESS,
        LEVER_BOTTOM_HARNESS,
        EVERY_TWO_HARNESS,
        LIVE_BUS
    }

    private static final Mode MODE = Mode.LIVE_BUS;

    @Override
    public void start(Stage primaryStage) throws Exception {

        BusSource bus = BusSource.fromArguments(
                getParameters().getRaw()
        );

        System.out.println("Bus: " + bus.describe());
        StateBuilder stateBuilder = new StateBuilder();
        LatestState latestState = new LatestState();
        OutgoingMessages outgoingMessages = new OutgoingMessages();

        ControlCenterManager scheduler =
                new ControlCenterManager(latestState, outgoingMessages);

        BusMessageDispatcher schedulerBus = bus.open();
        schedulerBus.subscribe(Topics.FIRE, Topics.ALL);

        for (int elevator = 1; elevator <= 4; elevator++) {
            schedulerBus.subscribe(Topics.KEY, elevator);
            schedulerBus.subscribe(Topics.CABIN_STATUS, elevator);
            schedulerBus.subscribe(Topics.CABIN_CALL, elevator);
        }

        schedulerBus.subscribe(Topics.UP_CALL, Topics.NONE);
        schedulerBus.subscribe(Topics.DOWN_CALL, Topics.NONE);

        Thread schedulerThread = new Thread(() -> {
            try {
                scheduler.run();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }, "control-center-scheduler");

        schedulerThread.setDaemon(true);
        schedulerThread.start();

        List<CabinAssembly> cars = new ArrayList<>();
        List<CabinView> views = new ArrayList<>();

        ShaftSpec spec = new ShaftSpec(
                MotionEngine.FLOORS,
                MotionEngine.FLOOR_HEIGHT,
                MotionEngine.LEVER_MARGIN,
                MotionEngine.CRUISE_SPEED,
                MotionEngine.ACCELERATION,
                MotionEngine.DECELERATION
        );

        for (int n = BusCodes.ELEVATOR_1;
             n <= BusCodes.ELEVATOR_4;
             n++) {

            CabinAssembly car = new CabinAssembly(n, bus.open());

            cars.add(car);

            views.add(new CabinView(
                    "Elevator " + n,
                    car.engine(),
                    car.trip()::getNudgingFloor,
                    spec
            ));
        }

        CabinAssembly car1 = cars.get(0);

        List<SimulationManager> managers = new ArrayList<>();

        for (CabinAssembly car : cars) {
            SimulationManager manager = new SimulationManager(
                    car.trip(),
                    car.engine()::tick
            );

            manager.setBeforeStep(car.gateway()::update);
            managers.add(manager);
        }

        PassengerPanels passengerPanels = new PassengerPanels();
        passengerPanels.connect(bus.open());

        ElevatorSystem elevators = new ElevatorSystem(
                views,
                managers,
                bus
        );

        elevators.startDoors();
        CommandCenterView commandCenterView = new CommandCenterView();
        Manager commandCenterManager =
                new SoftwareBusManager("localhost", 6000);

        commandCenterManager.start(commandCenterView);

        Thread schedulerBusThread = new Thread(() -> {
            while (!Thread.currentThread().isInterrupted()) {
                try {
                    updateControlCenterState(schedulerBus, stateBuilder);

                    if (stateBuilder.isDirty()) {
                        latestState.UpdateState(stateBuilder.BuildNewState());
                    }

                    sendControlCenterMessages(
                            schedulerBus,
                            outgoingMessages,
                            stateBuilder
                    );

                    Thread.sleep(100);

                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        }, "control-center-bus");

        schedulerBusThread.setDaemon(true);
        schedulerBusThread.start();

        IntegratedDisplay display = new IntegratedDisplay(
                elevators,
                passengerPanels,
                commandCenterView.getRoot()
        );

        display.show(primaryStage);



        SimulationManager manager1 = managers.get(0);
        Runnable gateway1 = car1.gateway()::update;

        if (MODE == Mode.TOP_BOTTOM_HARNESS) {
            TopAndBottomHarness scenario =
                    new TopAndBottomHarness(bus.open());

            manager1.setBeforeStep(() -> {
                scenario.update();
                gateway1.run();
            });

        } else if (MODE == Mode.NUDGE_HARNESS) {
            NudgeHarness scenario =
                    new NudgeHarness(bus.open(), car1.trip());

            manager1.setBeforeStep(() -> {
                scenario.update();
                gateway1.run();
            });

        } else if (MODE == Mode.LEVER_TOP_HARNESS
                || MODE == Mode.LEVER_BOTTOM_HARNESS) {

            Direction runaway =
                    MODE == Mode.LEVER_TOP_HARNESS
                            ? Direction.Up
                            : Direction.Down;

            LeverStopHarness scenario = new LeverStopHarness(
                    car1.engine(),
                    bus.open(),
                    BusCodes.ELEVATOR_1,
                    runaway,
                    40
            );

            manager1.setBeforeStep(() -> {
                scenario.update();
                gateway1.run();
            });

        } else if (MODE == Mode.EVERY_TWO_HARNESS) {
            EveryTwoHarness scenario =
                    new EveryTwoHarness(bus.open());

            manager1.setBeforeStep(() -> {
                scenario.update();
                gateway1.run();
            });
        }

        List<CabinRunner> runners = new ArrayList<>();

        for (int i = 0; i < cars.size(); i++) {

            FloorSequencer sequencer =
                    MODE == Mode.DEMO
                            ? new FloorSequencer(
                            cars.get(i).trip(),
                            DEMO_ROUTES[i],
                            2.0
                    )
                            : null;

            runners.add(new CabinRunner(
                    "elevator-" + (i + 1),
                    managers.get(i),
                    sequencer
            ));
        }

        primaryStage.setOnCloseRequest(event -> {
            runners.forEach(CabinRunner::stop);
            passengerPanels.stop();
            elevators.stop();
            schedulerBusThread.interrupt();
            schedulerThread.interrupt();
            commandCenterManager.stop();
            bus.close();
        });

        runners.forEach(CabinRunner::start);
    }

    private static void updateControlCenterState(
            BusMessageDispatcher bus,
            StateBuilder sb
    ) {
        var message = bus.get(Topics.FIRE, Topics.ALL);
        while (message.isPresent()) {
            sb.setFire(message.get().flag(1));
            message = bus.get(Topics.FIRE, Topics.ALL);
        }

        for (int elevator = 1; elevator <= 4; elevator++) {
            int index = elevator - 1;

            message = bus.get(Topics.KEY, elevator);
            while (message.isPresent()) {
                sb.setKey(index, message.get().flag(1));
                message = bus.get(Topics.KEY, elevator);
            }

            message = bus.get(Topics.CABIN_STATUS, elevator);
            while (message.isPresent()) {
                sb.AddStopped(index, message.get().flag(1));
                sb.AddCabinLocation(index, message.get().payload(2));
                sb.AddCabinDirection(index, message.get().payload(3));
                message = bus.get(Topics.CABIN_STATUS, elevator);
            }

            message = bus.get(Topics.CABIN_CALL, elevator);
            while (message.isPresent()) {
                sb.AddCabinRequest(index, message.get().payload(1));
                message = bus.get(Topics.CABIN_CALL, elevator);
            }
        }

        message = bus.get(Topics.UP_CALL, Topics.NONE);
        while (message.isPresent()) {
            sb.AddUpRequest(message.get().payload(1));
            message = bus.get(Topics.UP_CALL, Topics.NONE);
        }

        message = bus.get(Topics.DOWN_CALL, Topics.NONE);
        while (message.isPresent()) {
            sb.AddDownRequest(message.get().payload(1));
            message = bus.get(Topics.DOWN_CALL, Topics.NONE);
        }
    }

    private static void sendControlCenterMessages(
            BusMessageDispatcher bus,
            OutgoingMessages outgoing,
            StateBuilder sb
    ) {
        ReturnMessages message;

        while ((message = outgoing.poll()) != null) {
            switch (message) {
                case ReturnMessages.GOTO g ->
                        bus.publish(Message.gotoFloor(
                                g.ElevatorNum() + 1, g.FloorNum()
                        ));

                case ReturnMessages.ServiceFloor s ->

                        bus.publish(Message.service(
                                s.ElevatorNum() + 1, s.FloorNum()
                        ));

                case ReturnMessages.ClearRequest c -> {
                    bus.publish(Message.clearRequest(
                            c.FloorNum(), c.Direction()
                    ));
                    sb.RemoveHallRequest(c.FloorNum(), c.Direction());
                }

                case ReturnMessages.ClearButtons b -> {
                    bus.publish(Message.clearButtons(
                            b.ElevatorNum() + 1, b.ButtonNum()
                    ));
                    sb.RemoveCabinRequest(
                            b.ElevatorNum(), b.ButtonNum()
                    );
                }
            }
        }
    }

    public static void main(String[] args) {
        launch(args);
    }
}
