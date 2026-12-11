package uk.mark.obddash

/**
 * Plain-English meanings for the most common standard (generic) OBD2 fault codes.
 * Generic codes (P0xxx, P2xxx, P3xxx, U0xxx) mean the same on every make, so these are right
 * on a mate's car too. Maker-specific codes (mostly P1xxx) only get a rough "which part" answer.
 */
object FaultCodes {

    enum class Urgency(val label: String) {
        OK("OK to drive"),
        SOON("Get it checked soon"),
        STOP("Stop safely and get help")
    }

    class Info(val meaning: String, val urgency: Urgency)

    private val OK = Urgency.OK
    private val SOON = Urgency.SOON
    private val STOP = Urgency.STOP

    private val table: Map<String, Info> = mapOf(
        // Air / fuel metering
        "P0100" to Info("Air flow sensor (MAF) circuit fault. Often a dirty or loose sensor.", SOON),
        "P0101" to Info("Air flow sensor (MAF) reading out of range. Often dirty, or an air leak after it.", SOON),
        "P0102" to Info("Air flow sensor (MAF) signal low. Check its plug and wiring.", SOON),
        "P0103" to Info("Air flow sensor (MAF) signal high. Check its plug and wiring.", SOON),
        "P0105" to Info("Manifold pressure sensor (MAP) circuit fault.", SOON),
        "P0106" to Info("Manifold pressure sensor (MAP) reading out of range. Often a vacuum leak or bad sensor.", SOON),
        "P0107" to Info("Manifold pressure sensor (MAP) signal low.", SOON),
        "P0108" to Info("Manifold pressure sensor (MAP) signal high.", SOON),
        "P0110" to Info("Intake air temperature sensor circuit fault.", OK),
        "P0112" to Info("Intake air temperature sensor reading low.", OK),
        "P0113" to Info("Intake air temperature sensor reading high. Often unplugged or broken wire.", OK),
        "P0115" to Info("Coolant temperature sensor circuit fault. Watch the temperature gauge.", SOON),
        "P0116" to Info("Coolant temperature sensor reading out of range.", SOON),
        "P0117" to Info("Coolant temperature sensor reading low.", SOON),
        "P0118" to Info("Coolant temperature sensor reading high. Often the sensor or its plug.", SOON),
        "P0120" to Info("Throttle position sensor circuit fault.", SOON),
        "P0121" to Info("Throttle position sensor reading out of range.", SOON),
        "P0122" to Info("Throttle position sensor signal low.", SOON),
        "P0123" to Info("Throttle position sensor signal high.", SOON),
        "P0125" to Info("Engine takes too long to warm up. Often a stuck-open thermostat.", OK),
        "P0128" to Info("Engine running too cool. Usually the thermostat stuck open.", OK),
        "P0130" to Info("Front oxygen (lambda) sensor circuit fault.", OK),
        "P0131" to Info("Front oxygen (lambda) sensor voltage low.", OK),
        "P0132" to Info("Front oxygen (lambda) sensor voltage high.", OK),
        "P0133" to Info("Front oxygen (lambda) sensor slow to respond. Usually a worn sensor.", OK),
        "P0134" to Info("Front oxygen (lambda) sensor not responding.", OK),
        "P0135" to Info("Front oxygen (lambda) sensor heater fault. Usually the sensor needs replacing.", OK),
        "P0136" to Info("Rear oxygen (lambda) sensor circuit fault.", OK),
        "P0137" to Info("Rear oxygen (lambda) sensor voltage low.", OK),
        "P0138" to Info("Rear oxygen (lambda) sensor voltage high.", OK),
        "P0140" to Info("Rear oxygen (lambda) sensor not responding.", OK),
        "P0141" to Info("Rear oxygen (lambda) sensor heater fault. Usually the sensor needs replacing.", OK),
        "P0171" to Info("Engine running lean (too much air). Often a vacuum leak, dirty air flow sensor or weak fuel pump.", SOON),
        "P0172" to Info("Engine running rich (too much fuel). Often a leaking injector, dirty air flow sensor or bad sensor.", SOON),
        "P0174" to Info("Engine running lean on bank 2. Often a vacuum leak.", SOON),
        "P0175" to Info("Engine running rich on bank 2.", SOON),
        "P0190" to Info("Fuel rail pressure sensor circuit fault.", SOON),
        "P0191" to Info("Fuel rail pressure sensor reading out of range.", SOON),
        "P0201" to Info("Injector 1 circuit fault.", SOON),
        "P0202" to Info("Injector 2 circuit fault.", SOON),
        "P0203" to Info("Injector 3 circuit fault.", SOON),
        "P0204" to Info("Injector 4 circuit fault.", SOON),
        "P0217" to Info("Engine overheating. Stop and let it cool, then check the coolant.", STOP),
        "P0219" to Info("Engine has been over-revved.", OK),
        "P0230" to Info("Fuel pump circuit fault. The car may cut out or not start.", SOON),
        "P0234" to Info("Turbo overboost. Often a sticking wastegate or boost sensor.", SOON),
        "P0299" to Info("Turbo underboost (low power). Often a split boost hose or turbo fault.", SOON),
        // Misfires
        "P0300" to Info("Random misfires on several cylinders. Often spark plugs, coil pack, or an air leak.", SOON),
        "P0301" to Info("Misfire on cylinder 1. Often a spark plug or ignition coil.", SOON),
        "P0302" to Info("Misfire on cylinder 2. Often a spark plug or ignition coil.", SOON),
        "P0303" to Info("Misfire on cylinder 3. Often a spark plug or ignition coil.", SOON),
        "P0304" to Info("Misfire on cylinder 4. Often a spark plug or ignition coil.", SOON),
        "P0325" to Info("Knock sensor circuit fault.", OK),
        "P0327" to Info("Knock sensor signal low. Often its plug or wiring.", OK),
        "P0328" to Info("Knock sensor signal high.", OK),
        "P0335" to Info("Crankshaft position sensor fault. The engine may cut out or not start.", SOON),
        "P0336" to Info("Crankshaft position sensor reading out of range. The engine may cut out.", SOON),
        "P0340" to Info("Camshaft position sensor fault. May be hard to start.", SOON),
        "P0341" to Info("Camshaft position sensor reading out of range. Can be the sensor or cam timing.", SOON),
        "P0351" to Info("Ignition coil A circuit fault.", SOON),
        "P0352" to Info("Ignition coil B circuit fault.", SOON),
        "P0353" to Info("Ignition coil C circuit fault.", SOON),
        "P0380" to Info("Glow plug circuit fault (diesel). May be hard to start when cold.", OK),
        "P0400" to Info("EGR valve flow fault.", OK),
        "P0401" to Info("EGR valve flow too low. Usually a clogged EGR valve.", OK),
        "P0402" to Info("EGR valve flow too high. EGR valve may be stuck open.", SOON),
        "P0403" to Info("EGR valve circuit fault.", OK),
        "P0420" to Info("Catalytic converter not working well enough. Could be the cat or a rear lambda sensor. May fail the MOT.", OK),
        "P0430" to Info("Catalytic converter (bank 2) not working well enough.", OK),
        "P0440" to Info("Fuel vapour (EVAP) system fault. Often the fuel cap.", OK),
        "P0441" to Info("Fuel vapour (EVAP) purge flow fault.", OK),
        "P0442" to Info("Small fuel vapour leak. Check the fuel cap is tight.", OK),
        "P0443" to Info("Fuel vapour purge valve circuit fault.", OK),
        "P0446" to Info("Fuel vapour vent valve fault.", OK),
        "P0455" to Info("Large fuel vapour leak. Often the fuel cap is loose or missing.", OK),
        "P0456" to Info("Very small fuel vapour leak. Often the fuel cap seal.", OK),
        "P0480" to Info("Radiator cooling fan circuit fault. Watch the temperature in traffic.", SOON),
        "P0500" to Info("Vehicle speed sensor fault. The speedo may not work.", SOON),
        "P0501" to Info("Vehicle speed sensor reading out of range.", SOON),
        "P0505" to Info("Idle control fault. The idle may be rough or stall.", SOON),
        "P0506" to Info("Idle speed lower than expected. Often a dirty throttle body.", OK),
        "P0507" to Info("Idle speed higher than expected. Often an air leak or dirty throttle body.", OK),
        "P0520" to Info("Oil pressure sensor circuit fault. Check the oil level.", SOON),
        "P0524" to Info("Oil pressure too low. Stop and check the oil level now.", STOP),
        "P0560" to Info("System voltage fault. Check the battery and alternator.", SOON),
        "P0562" to Info("System voltage low. Often the battery or alternator.", SOON),
        "P0563" to Info("System voltage high. Often the alternator regulator.", SOON),
        "P0600" to Info("Engine computer communication fault.", SOON),
        "P0601" to Info("Engine computer memory fault.", SOON),
        "P0603" to Info("Engine computer keep-alive memory fault. Often after a flat battery.", OK),
        "P0605" to Info("Engine computer internal fault.", SOON),
        "P0700" to Info("Gearbox computer has stored a fault. It needs its own reader.", SOON),
        "P0705" to Info("Gear selector position sensor fault.", SOON),
        "P0715" to Info("Gearbox input speed sensor fault.", SOON),
        "P0730" to Info("Wrong gear ratio in the gearbox.", SOON),
        // Common P2 codes
        "P2002" to Info("Diesel particulate filter (DPF) not working well enough. Often needs a regeneration.", SOON),
        "P2135" to Info("Throttle position sensors disagree. May go into limp mode.", SOON),
        "P2187" to Info("Engine running lean at idle. Often a vacuum leak.", SOON),
        "P2188" to Info("Engine running rich at idle.", SOON),
        "P2195" to Info("Front oxygen (lambda) sensor stuck lean.", OK),
        "P2196" to Info("Front oxygen (lambda) sensor stuck rich.", OK),
        "P2463" to Info("Diesel particulate filter (DPF) is blocked with soot. Needs a long fast drive or a forced regen.", SOON),
        // Network
        "U0001" to Info("Car's computer network (CAN bus) fault.", SOON),
        "U0073" to Info("Car's computer network (CAN bus) off.", SOON),
        "U0100" to Info("Lost contact with the engine computer.", SOON),
        "U0101" to Info("Lost contact with the gearbox computer.", SOON),
        "U0121" to Info("Lost contact with the ABS module.", SOON),
        "U0140" to Info("Lost contact with the body control module.", SOON),
        "U0155" to Info("Lost contact with the instrument cluster.", OK),
    )

    fun lookup(code: String): Info? = table[code.uppercase().trim()]

    /** Which area of the car a code is about, from its letter and digits, for codes not in the table. */
    fun area(code: String): String {
        val c = code.uppercase().trim()
        if (c.length < 4) return "Unknown"
        return when (c[0]) {
            'B' -> "Body (airbags, seats, lights, central locking)"
            'C' -> "Chassis (ABS, brakes, steering, suspension)"
            'U' -> "Car's computer network"
            'P' -> when (c[2]) {
                '0', '1', '2' -> "Fuel and air"
                '3' -> "Ignition and misfires"
                '4' -> "Emissions"
                '5' -> "Speed, idle and electrics"
                '6' -> "Engine computer"
                '7', '8', '9' -> "Gearbox"
                'A' -> "Hybrid system"
                else -> "Engine"
            }
            else -> "Unknown"
        }
    }

    /** True for manufacturer-specific codes: P1xxx, and B/C/U codes with a second digit of 1 or 2. */
    fun isMakerSpecific(code: String): Boolean {
        val c = code.uppercase().trim()
        if (c.length < 2) return false
        return if (c[0] == 'P') c[1] == '1' else c[1] == '1' || c[1] == '2'
    }

    /** One line for the Faults screen. */
    fun describe(code: String): String {
        val info = lookup(code)
        if (info != null) return "$code: ${info.meaning}\n      → ${info.urgency.label}"
        val where = area(code)
        return if (isMakerSpecific(code))
            "$code: A maker's own code ($where). Search \"$code\" with the car's make and model, or ask Rusty."
        else
            "$code: $where. Not in the built-in list, so search it online or ask Rusty."
    }

    /** Short version to be spoken by the dash. */
    fun spoken(code: String): String {
        val letters = code.toCharArray().joinToString(" ")
        val info = lookup(code) ?: return "$letters, ${area(code).substringBefore(" (")} fault"
        return "$letters, ${info.meaning.substringBefore(". ")}. ${info.urgency.label}"
    }
}
