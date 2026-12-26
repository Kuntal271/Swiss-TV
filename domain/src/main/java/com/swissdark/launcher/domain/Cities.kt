package com.swissdark.launcher.domain

/** Cities Home can show the weather for. The key is what settings store. */
object Cities {
    data class City(val key: String, val name: String, val latitude: Double, val longitude: Double)

    val all = listOf(
        City("mumbai", "Mumbai", 19.0760, 72.8777),
        City("delhi", "Delhi", 28.6139, 77.2090),
        City("bengaluru", "Bengaluru", 12.9716, 77.5946),
        City("pune", "Pune", 18.5204, 73.8567),
        City("chennai", "Chennai", 13.0827, 80.2707),
        City("hyderabad", "Hyderabad", 17.3850, 78.4867),
        City("kolkata", "Kolkata", 22.5726, 88.3639),
        City("jaipur", "Jaipur", 26.9124, 75.7873),
        City("kochi", "Kochi", 9.9312, 76.2672),
        City("ahmedabad", "Ahmedabad", 23.0225, 72.5714),
    )

    fun byKey(key: String): City? = all.firstOrNull { it.key == key }

    /** The city after [key], wrapping round; an unknown key gives the first. */
    fun next(key: String): City = all[(all.indexOfFirst { it.key == key } + 1) % all.size]
}
