
import api.Direction;
import api.ShaftSpec;
import assembly.CabinAssembly;
import assembly.CabinRunner;
import bus.BusCodes;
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
            bus.close();
        });

        runners.forEach(CabinRunner::start);
    }

    public static void main(String[] args) {
        launch(args);
    }
}
