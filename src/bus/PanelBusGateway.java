package bus;

import Panel.ElevatorPanel.ElevatorPanel;
import Panel.FloorPanel.FloorPanel;
import Utilities.Message;

import java.util.Optional;

/**
 * Connects the passenger facing panels to the bus, using Team03's message catalog.
 *
 * Out: a floor button in the car sends CABIN_CALL, the up and down buttons on a floor send UP_CALL and DOWN_CALL.
 * In: CABIN_STATUS moves the floor displays, ARRIVAL_CHIME plays the ding, CLEAR_BUTTONS and CLEAR_REQUEST
 * turn off the lit buttons.
 *
 * The panels are JavaFX nodes, so update() must be called on the JavaFX thread (an AnimationTimer), never on a
 * car's thread. Button presses also arrive on the JavaFX thread, so this connection has a single user.
 */
public class PanelBusGateway {

    //Subscribed with subtopic ALL, which on the bus means "any elevator". The message's own subtopic says which one.
    private static final int[] TOPICS = {BusCodes.CABIN_STATUS, BusCodes.ARRIVAL_CHIME,
            BusCodes.CLEAR_BUTTONS, BusCodes.CLEAR_REQUEST};

    private final BusMessageDispatcher bus;
    private final ElevatorPanel carPanel;
    private final int carElevator;          //which elevator the car panel sits in
    private final FloorPanel[] floorPanels; //index 0 is floor 1

    /**
     * Creates the gateway and connects the panel buttons to the bus.
     *
     * @param bus software-bus connection used only by the panels
     * @param carPanel panel inside the car, its elevator number is the bus subtopic
     * @param floorPanels one panel per floor, index 0 is floor 1
     * @throws IllegalArgumentException if the elevator number is not 1 to 4
     */
    public PanelBusGateway(BusMessageDispatcher bus, ElevatorPanel carPanel, FloorPanel[] floorPanels) {
        if (carPanel.getElevatorNum() < BusCodes.ELEVATOR_1 || carPanel.getElevatorNum() > BusCodes.ELEVATOR_4) {
            throw new IllegalArgumentException("elevator must be 1 to 4: " + carPanel.getElevatorNum());
        }
        this.bus = bus;
        this.carPanel = carPanel;
        this.carElevator = carPanel.getElevatorNum();
        this.floorPanels = floorPanels;

        bus.register();
        for (int topic : TOPICS) {
            bus.subscribe(topic, BusCodes.ALL);
        }

        //Passenger presses a floor button in the car
        carPanel.setFloorRequestHandler(floor -> bus.publish(Message.cabinCall(carElevator, floor)));

        //Passenger presses up or down on a floor
        for (int i = 0; i < floorPanels.length; i++) {
            int floor = i + 1;
            floorPanels[i].setDirectionRequestHandler(direction -> {
                if (direction == Panel.Direction.UP) {
                    bus.publish(Message.upCall(floor));
                } else if (direction == Panel.Direction.DOWN) {
                    bus.publish(Message.downCall(floor));
                }
            });
        }
    }

    /** Reads everything waiting on the bus and updates the panels. Call from the JavaFX thread. */
    public void update() {
        Optional<Message> message = bus.get(BusCodes.CABIN_STATUS, BusCodes.ALL);
        while (message.isPresent()) {
            showStatus(message.get());
            message = bus.get(BusCodes.CABIN_STATUS, BusCodes.ALL);
        }

        message = bus.get(BusCodes.ARRIVAL_CHIME, BusCodes.ALL);
        while (message.isPresent()) {
            chime(message.get());
            message = bus.get(BusCodes.ARRIVAL_CHIME, BusCodes.ALL);
        }

        message = bus.get(BusCodes.CLEAR_BUTTONS, BusCodes.ALL);
        while (message.isPresent()) {
            clearButton(message.get());
            message = bus.get(BusCodes.CLEAR_BUTTONS, BusCodes.ALL);
        }

        message = bus.get(BusCodes.CLEAR_REQUEST, BusCodes.ALL);
        while (message.isPresent()) {
            clearRequest(message.get());
            message = bus.get(BusCodes.CLEAR_REQUEST, BusCodes.ALL);
        }
    }

    /** CABIN_STATUS: P1 stopped, P2 floor, P3 direction. */
    private void showStatus(Message message) {
        int elevator = message.subtopic();
        int floor = message.payload(2);
        //The panels throw on a bad number, and an exception here would stop the JavaFX timer, so skip it
        if (elevator < BusCodes.ELEVATOR_1 || elevator > BusCodes.ELEVATOR_4 || !isFloor(floor)) {
            return;
        }
        Panel.Direction direction = toPanelDirection(message.payload(3));
        for (FloorPanel panel : floorPanels) {
            panel.updateElevatorStatus(elevator, floor, direction);
        }
        if (elevator == carElevator) {
            carPanel.updateFloorDisplay(floor);
            carPanel.updateDirDisplay(direction);
        }
    }

    /** ARRIVAL_CHIME: P1 floor, P2 leaving direction. One ding per arrival, it all plays on the same speakers. */
    private void chime(Message message) {
        int floor = message.payload(1);
        if (message.subtopic() == carElevator) {
            carPanel.ding();
        } else if (isFloor(floor)) {
            floorPanels[floor - 1].ding();
        }
    }

    /** CLEAR_BUTTONS: P1 button in the car panel to turn off. */
    private void clearButton(Message message) {
        int floor = message.payload(1);
        if (message.subtopic() == carElevator && isFloor(floor)) {
            carPanel.resetBtn(floor);
        }
    }

    /** CLEAR_REQUEST: P1 hallway floor, P2 button (1 up, 2 down, 3 both). */
    private void clearRequest(Message message) {
        int floor = message.payload(1);
        int buttons = message.payload(2);
        if (!isFloor(floor)) {
            return;
        }
        FloorPanel panel = floorPanels[floor - 1];
        if (buttons == Message.DIR_BOTH || toPanelDirection(buttons) == panel.getRequestedDirection()) {
            panel.updateDirection(Panel.Direction.IDLE);   //does not send a call, only requestDirection does
        }
    }

    private boolean isFloor(int floor) {
        return floor >= 1 && floor <= floorPanels.length;
    }

    //Bus direction values: 0 idle, 1 up, 2 down
    private static Panel.Direction toPanelDirection(int busValue) {
        if (busValue == BusCodes.DIR_UP) return Panel.Direction.UP;
        if (busValue == BusCodes.DIR_DOWN) return Panel.Direction.DOWN;
        return Panel.Direction.IDLE;
    }
}