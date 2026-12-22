package com.rokid.context.phone.ui.settings.library

import com.rokid.context.work.library.LibraryObject
import com.rokid.context.work.library.ObjectRefusal

/** An enrolled person as the People tab lists them: name, the relation if set and the small thumbnail. Read-only; the face data itself never reaches this screen. */
class LibraryPerson(val name: String, val relation: String?, val thumbnail: ByteArray?)

/** A vehicle as the Vehicles tab lists it: ONLY its kind. The owner's free-text label and the vehicle's number are personal data and never reach this screen; rows read "Car 1", "Bike 2". */
data class LibraryVehicle(val kind: String)

/** What the Library shows. Names, categories, notes and photos are the owner's own words and pictures: never logged, never part of saved state. */
data class LibraryUiState(
    val loading: Boolean = true,
    val busy: Boolean = false,
    val people: List<LibraryPerson> = emptyList(),
    /** Saved faces whose entry exists but cannot be read right now (a count only). */
    val peopleUnreadable: Int = 0,
    /** The whole roster cannot be read: the tab shows the plain line and nothing else. */
    val peopleBlocked: Boolean = false,
    val vehicles: List<LibraryVehicle> = emptyList(),
    /** Names of the manual places (pins). */
    val places: List<String> = emptyList(),
    val objects: List<LibraryObject> = emptyList(),
    /** Ids of object records that cannot be read: listed with a Remove action. */
    val unreadableObjects: List<String> = emptyList(),
    /** Stored files that could not be read at all (no id): only Delete all removes them. */
    val hiddenFiles: Int = 0,
    /** False when the Objects folder could not be listed: the tab says so and offers no change. */
    val objectsReadable: Boolean = true,
    /** The id of the object just added: the screen opens its detail once and acknowledges. */
    val created: String? = null,
    val message: String? = null,
    val messageIsError: Boolean = false,
)

/** All the Library's words, pure so a JVM test can pin them. */
object LibraryModel {
    const val TITLE = "Library"
    const val ROW_TITLE = "Library"
    const val ROW_SUBTITLE = "People, vehicles, places and objects"
    val TABS = listOf("People", "Vehicles", "Places", "Objects")
    const val PEOPLE_EMPTY = "Nobody is enrolled yet."
    const val PEOPLE_UNREADABLE = "Saved faces cannot be read right now; naming is paused until they can be. If this stays, use Delete all in Settings or contact support."
    const val MANAGE_PEOPLE = "Manage people"
    const val ADD_PERSON = "Add person"
    const val VEHICLES_EMPTY = "No vehicles yet."
    const val VEHICLES_NOTE = "Vehicle numbers are kept private: add, change or remove vehicles in Model privacy."
    const val MANAGE_VEHICLES = "Manage vehicles"
    const val ADD_VEHICLE = "Add vehicle"
    const val PLACES_EMPTY = "No places pinned yet."
    const val OPEN_PLACE_GUIDE = "Open Place Guide"
    const val OBJECTS_NOTE = "Saved for later use: automatic recognition of objects comes later."
    const val OBJECTS_EMPTY = "No objects yet. Add one, then add photos that look like it and photos that do not."
    const val OBJECTS_UNREADABLE_LIST = "The Library cannot be read right now. Try again in a moment."
    const val HIDDEN_FILES = "Some stored items cannot be read. Delete all in Settings removes them."
    const val UNREADABLE_OBJECT = "An object that cannot be read"
    const val REMOVE = "Remove"
    const val ADD_OBJECT = "Add object"
    const val NAME_LABEL = "Name"
    const val CATEGORY_LABEL = "Category"
    const val CUSTOM_CATEGORY = "Custom..."
    const val CUSTOM_LABEL = "Your category"
    const val NOTES_LABEL = "Notes (optional)"
    const val SAVE = "Save"
    const val CANCEL = "Cancel"
    const val POSITIVE = "Looks like this"
    const val NEGATIVE = "Not this"
    const val ADD_POSITIVE_PHOTOS = "Add photos: looks like this"
    const val ADD_NEGATIVE_PHOTOS = "Add photos: not this"
    const val DELETE_OBJECT = "Delete object"
    const val DELETE_TITLE = "Delete this object?"
    const val DELETE_TEXT = "The object and all its photos are removed from this phone."
    const val DELETE_CONFIRM = "Delete"
    const val PHOTO_GONE = "Photo cannot be shown"
    const val PICKER_UNAVAILABLE = "No photo picker is available on this phone."
    const val FAILED = "Something went wrong. Try again."

    /** "Car 1" / "Bike 2": the kind and the row's running number. */
    fun vehicleName(kind: String, number: Int) = "${if (kind == "motorcycle") "Bike" else "Car"} $number"
    fun count(label: String, n: Int) = "$label: $n"
    fun objectLine(o: LibraryObject) = "${o.category} · ${o.positive} like this · ${o.negative} not this"

    fun refusal(r: ObjectRefusal): String = when (r) {
        ObjectRefusal.NAME -> "Enter a name of 1 to 40 characters."
        ObjectRefusal.CATEGORY -> "Choose a category, or type your own (up to 30 characters)."
        ObjectRefusal.NOTES -> "Notes can be up to 200 characters."
        ObjectRefusal.DUPLICATE -> "You already have an object with that name in this category."
        ObjectRefusal.TOO_MANY_OBJECTS -> "The Library holds up to 100 objects. Remove one to add another."
        ObjectRefusal.TOO_MANY_PHOTOS -> "An object holds up to 8 photos of each kind (16 in all)."
        ObjectRefusal.NOT_AN_IMAGE -> "That file is not a photo this phone can read."
        ObjectRefusal.TOO_BIG -> "That photo is over 12 MB."
        ObjectRefusal.UNREADABLE_STORE -> "The Library cannot be read right now. Try again in a moment."
        ObjectRefusal.MISSING -> "That object could not be found or read."
        ObjectRefusal.NOT_STORED -> "Not saved. Try again."
        ObjectRefusal.NOT_REMOVED -> "Not removed. Try again."
    }

    /** "Added 2 photos." and, when some were refused, the reason of the first refusal. */
    fun photosReport(added: Int, refused: List<ObjectRefusal>): String =
        ((if (added > 0) "Added $added photo${if (added == 1) "" else "s"}. " else "") + (refused.firstOrNull()?.let { (if (refused.size > 1) "${refused.size} not added. " else "Not added. ") + refusal(it) } ?: "")).trim()
}
