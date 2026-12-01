package bus;

import api.Direction;
import api.MotionControllerAPI;
import manager.TripController;
import sim.MotionEngine;
import Utilities.Message;
import java.util.ArrayDeque;
import java.util.Optional;

/**
 * Translates between elevator cabin state and software-bus messages.
 */
public class BusCabinGateway {

    //The topics that ask this cabin to go to a floor. All three carry the floor in payload byte 1.
    //We have no doors, so GOTO (keep doors closed) and SERVICE (open doors) are treated like CABIN_CALL.
    private static final int[] CALL_TOPICS = {BusCodes.GOTO, BusCodes.SERVICE};

    //How often CABIN_STATUS is repeated while nothing changes. The command center calls a car stale after 5 s.
    private static final long STATUS_REPEAT_NANOS = 1_000_000_000L;

    private final MotionControllerAPI motion;
    private final TripController trip;
    private final BusMessageDispatcher bus;
    private final int elevator;
    private final ArrayDeque<Integer> pendingFloors = new ArrayDeque<>();
    private boolean fireMode = false;   //true from a fire alert until the key is turned
    private boolean fireDoorsOpen = false;  //true once we have told the doors to open at floor 1 during a fire
    private boolean outOfService = false;   //true after the command center takes this car out of service
    private long lastServiceTime = 0;       //System.nanoTime() of the last SERVICE_STATUS
    private boolean serviceAnnounced = false;
    private boolean doorBlocked = false; // latest DOOR_STATUS: something is in the doorway
    private boolean doorOverweight = false; // latest DOOR_STATUS: the car is overloaded
    private boolean lastFault = false;  //false = no fault announced
    private int lastAlignment = -1;     //-1 = nothing announced yet
    private int lastStatus = -1;          //-1 = nothing announced yet
    private long lastStatusTime = 0;       //System.nanoTime() of the last CABIN_STATUS


    /**
     * Creates and initializes the BusCabinGateway instance.
     *
     * @param motion value for motion
     * @param trip trip controller for the cabin
     * @param bus software-bus instance
     * @param elevator elevator identifier
     * @throws IllegalArgumentException if an argument or state violates the method’s requirements
     */
    public BusCabinGateway(MotionControllerAPI motion, TripController trip,
                           BusMessageDispatcher bus, int elevator) {

        if (elevator < BusCodes.ELEVATOR_1 || elevator > BusCodes.ELEVATOR_4) {
            throw new IllegalArgumentException("elevator must be 1 to 4: " + elevator);
        }
        this.motion = motion;
        this.trip = trip;
        this.bus = bus;
        this.elevator = elevator;

        bus.register();
        for (int topic : CALL_TOPICS) {
            bus.subscribe(topic, elevator);
        }
        bus.subscribe(BusCodes.FIRE, BusCodes.ALL);     //building-wide, subtopic 0
        bus.subscribe(BusCodes.KEY, elevator);
        bus.subscribe(BusCodes.ELEVATOR_COMMAND, elevator);     //command center: take out of / return to service
        bus.subscribe(BusCodes.DOOR_STATUS, elevator);          //our door: blocked or overloaded keeps the car where it is
    }

    /**
     * Reads DOOR_STATUS from this car's door and keeps the latest values. P3 = 1 means something is in the
     * doorway and P4 = 1 means the car is overloaded. Either one keeps the car from starting a trip.
     */
    private void readDoorStatus() {
        Optional<Message> status = bus.get(BusCodes.DOOR_STATUS, elevator);
        while (status.isPresent()) {
            boolean blocked = status.get().payload(3) == 1;
            boolean overweight = status.get().payload(4) == 1;
            if (blocked != doorBlocked || overweight != doorOverweight) {
                System.out.println("Elevator " + elevator + (blocked || overweight
                        ? ": waiting, door " + (blocked ? "blocked" : "") + (blocked && overweight ? " and " : "") + (overweight ? "overloaded" : "")
                        : ": door clear"));
            }
            doorBlocked = blocked;
            doorOverweight = overweight;
            status = bus.get(BusCodes.DOOR_STATUS, elevator);
        }
    }

    /**
     * Reads ELEVATOR_COMMAND from the command center. P1 = 0 takes the car out of service: it finishes the trip
     * it is on, drops the waiting calls and ignores new ones. P1 = 1 puts it back in service.
     */
    private void readServiceCommands() {
        Optional<Message> command = bus.get(BusCodes.ELEVATOR_COMMAND, elevator);
        while (command.isPresent()) {
            boolean out = command.get().payload(1) == 0;
            if (out != outOfService) {
                System.out.println("Elevator " + elevator + (out ? ": out of service" : ": back in service"));
                serviceAnnounced = false;   //report the new state right away
            }
            outOfService = out;
            command = bus.get(BusCodes.ELEVATOR_COMMAND, elevator);
        }
    }

    /**
     * Reads FIRE and KEY messages. A fire alert (FIRE with P1 = 1) starts fire mode. A FIRE reset (P1 = 0) does not
     * end it: the cars stay at floor 1 with the doors open until the fireman's key is turned (KEY with P1 = 1) for this elevator.
     * A key turned when there is no fire does nothing.
     */
    private void readFireAndKey() {
        Optional<Message> fire = bus.get(BusCodes.FIRE, BusCodes.ALL);
        while (fire.isPresent()) {
            if (fire.get().payload(1) == 1) {
                if (!fireMode) {
                    System.out.println("Elevator " + elevator + ": fire alert, going to floor 1");
                }
                fireMode = true;
                pendingFloors.clear();      //the waiting calls are dropped
            } else if (fireMode) {
                //FIRE with P1 = 0 is the fire alarm reset: back to normal service, like turning the key
                fireMode = false;
                System.out.println("Elevator " + elevator + ": fire alarm reset, back in service");
                if (fireDoorsOpen) {
                    bus.publish(Message.doorCommand(elevator, false)); // all clear: let the doors close again
                    fireDoorsOpen = false;
                }
            }
            fire = bus.get(BusCodes.FIRE, BusCodes.ALL);
        }
        Optional<Message> key = bus.get(BusCodes.KEY, elevator);
        while (key.isPresent()) {
            if (fireMode && key.get().payload(1) == 1) {
                fireMode = false;
                System.out.println("Elevator " + elevator + ": key turned, back in service");
                if (fireDoorsOpen) {
                    bus.publish(Message.doorCommand(elevator, false));      //all clear: let the doors close again
                    fireDoorsOpen = false;
                }
            }
            key = bus.get(BusCodes.KEY, elevator);
        }
    }

    /**
     * During a fire, takes the car to floor 1 and opens the doors there. A trip already under way is finished first,
     * because the car cannot turn around between floors. Does nothing when no fire is active or a safety lever has locked the car out.
     */
    private void driveFire() {
        if (!fireMode || limitTripped() || trip.isTripActive() || motion.isMoving()) {
            return;
        }
        if (motion.isFloorAligned(1)) {
            if (!fireDoorsOpen) {
                bus.publish(Message.doorCommand(elevator, true));       //the doors stay open until the key is turned
                System.out.println("Elevator " + elevator + ": at floor 1, doors open until the key is turned");
                fireDoorsOpen = true;
            }
        } else {
            trip.goToFloor(1);
        }
    }

    /** Empty the bus into the waiting queue */
    private void readCalls() {
        boolean lockedOut = limitTripped() || fireMode || outOfService;  //a tripped car, a car in a fire, or one out of service does not serve calls
        if (lockedOut) {
            pendingFloors.clear();
        }

        //Calls from different topics are read one topic after the other, not in the order they were sent
        for (int topic : CALL_TOPICS) {
            Optional<Message> call = bus.get(topic, elevator);
            //Removes the oldest message each time until empty
            while (call.isPresent()) {
                int floor = call.get().payload(1);
                //skips a floor that is already waiting so a repeated button press doesn't queue twice
                if (!lockedOut && floor >= 1 && floor <= MotionEngine.FLOORS && !pendingFloors.contains(floor)) {
                    pendingFloors.addLast(floor);
                }
                call = bus.get(topic, elevator);
            }
        }
    }

    /** Take the next waiting floor when the cabin is free */
    private void startNextCall() {
        //Only starts a trip if the cabin is idle
        if (pendingFloors.isEmpty() || trip.isTripActive() || motion.isMoving()) {
            return;
        }
        // blocked or overloaded door keeps the car here and the call waits until the door is clear
        if (doorBlocked || doorOverweight) {
            return;
        }
        trip.goToFloor(pendingFloors.pollFirst());
    }

    /** Send on the bus only what has changed */
    /**
     * The direction the car will leave in after stopping at this floor: toward its next waiting call, or none.
     *
     * @param floor the floor the car stopped at
     * @return BusCodes.DIR_UP, BusCodes.DIR_DOWN or BusCodes.DIR_IDLE
     */
    private int leavingDirection(int floor) {
        Integer next = pendingFloors.peekFirst();
        if (next == null || next == floor) {
            return BusCodes.DIR_IDLE;
        }
        return next > floor ? BusCodes.DIR_UP : BusCodes.DIR_DOWN;
    }

    private void publishChanges() {
        boolean fault = limitTripped();
        if (fault != lastFault) {
            bus.publish(Message.carFault(elevator, fault));
            lastFault = fault;
        }

        //SERVICE_STATUS: on every change and repeated, so the command center knows the car is alive and can enable its button
        long nowService = System.nanoTime();
        if (!serviceAnnounced || nowService - lastServiceTime >= STATUS_REPEAT_NANOS) {
            bus.publish(Message.serviceStatus(elevator, !outOfService));
            serviceAnnounced = true;
            lastServiceTime = nowService;
        }

        //ALIGN: the sensors at the ends of the shaft. Bottom is the floor 1 zone and top is the floor 10 zone.
        int alignment = BusCodes.ALIGN_NONE;
        if (motion.isBottomAligned()) {
            alignment += BusCodes.ALIGN_BOTTOM;
        }
        if (motion.isTopAligned()) {
            alignment += BusCodes.ALIGN_TOP;
        }
        if (alignment != lastAlignment) {
            bus.publish(Message.ofPayload(BusCodes.ALIGN, elevator, alignment));
            lastAlignment = alignment;
        }

        //CABIN_STATUS: sent when it changes, and repeated every STATUS_REPEAT_NANOS so a listener can tell a live car from a silent one.
        //Moving (or levelling): stopped = 0, nearest floor, direction of travel. Stopped and level: stopped = 1, the floor, idle.
        boolean travelling = motion.isMoving() || trip.isTripActive();
        int floor = 0;
        int direction = BusCodes.DIR_IDLE;
        if (travelling) {
            int nearest = (int) Math.round(motion.getPosition() / MotionEngine.FLOOR_HEIGHT) + 1;
            floor = Math.max(1, Math.min(MotionEngine.FLOORS, nearest));
            direction = motion.getDirection() == Direction.Up ? BusCodes.DIR_UP : BusCodes.DIR_DOWN;
        } else {
            for (int f = 1; f <= MotionEngine.FLOORS; f++) {
                if (motion.isFloorAligned(f)) {
                    floor = f;
                }
            }
        }
        //A car stopped between floors (a tripped safety lever) has no floor to report
        if (floor == 0) {
            return;
        }
        int status = (travelling ? 0 : 1) * 1000 + floor * 10 + direction;   //one number that changes when anything we report changes

        // ARRIVAL_CHIME: when the car goes from moving to stopped and level at a floor. The panels play the ding.
        boolean wasTravelling = lastStatus >= 0 && lastStatus < 1000;
        if (!travelling && wasTravelling) {
            bus.publish(Message.arrivalChime(elevator, floor, leavingDirection(floor)));
        }

        long now = System.nanoTime();
        if (status != lastStatus || now - lastStatusTime >= STATUS_REPEAT_NANOS) {
            bus.publish(Message.ofPayload(BusCodes.CABIN_STATUS, elevator, travelling ? 0 : 1, floor, direction));
            lastStatus = status;
            lastStatusTime = now;
        }
    }

    /** Updates the component for the current simulation step.*/
    public void update() {
        readFireAndKey();
        readServiceCommands();
        readDoorStatus();
        readCalls();
        publishChanges(); //report the car's state first so a finished trip shows as stopped
        startNextCall(); //only then start the next queued call
        driveFire();      //in a fire: floor 1, doors open

    }

    /**
     * Reports whether either safety lever is tripped, which is the car's one fault.
     *
     * @return true when the top or the bottom lever has been hit
     */
    private boolean limitTripped() {
        return motion.isTopLimitTripped() || motion.isBottomLimitTripped();
    }
}