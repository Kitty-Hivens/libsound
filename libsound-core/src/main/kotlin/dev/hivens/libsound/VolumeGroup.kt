package dev.hivens.libsound

/**
 * One of an application's own volume sliders, such as its music or its
 * interface sounds.
 *
 * A desktop gives an application one volume to remember, whatever it plays. An
 * application that lets a person set the music apart from the notifications
 * needs a slider of its own for each, in the system's mixer as well as in its
 * settings, and this is what names one.
 *
 * Sinks of one backend that name the same group share one volume and one mute,
 * on every backend. Setting either on any of them sets it on all, and the next
 * sink of the group starts where the last one was. So a fade belongs in the
 * samples, where `libsound-dsp` has a `GainSink`, and not in the volume of a
 * group.
 *
 * Where [Capability.VOLUME_GROUPS] is present the group is in the system's mixer
 * too, and a person who moves the slider or mutes it there does it for all.
 * Windows draws one row for a group. Linux draws one for each open sink, and
 * they move together.
 *
 * ## What the system remembers
 *
 * Linux remembers a group by its [id], from one run to the next. Windows starts
 * every run at full, since what this library plays is not stored there. So an
 * application keeps the volume and the mute itself as well.
 *
 * An application that sets the volume and the mute it has stored before the
 * first [AudioSink.open] starts at the right ones everywhere.
 *
 * ## What becomes of the application's id
 *
 * WirePlumber files a volume under the application's id and offers no other key,
 * so on Linux a sink in a group goes to the server under an id of its own:
 * [SinkConfig.applicationId], a dot and the [id] of the group. That id matches
 * no `.desktop` entry, and a panel that sorts streams by it shows the
 * application once for each group. The name and the icon stay the application's.
 *
 * People's volumes are filed under that string, so both halves of it are for
 * good. Without an [SinkConfig.applicationId] the name stands in for it, and an
 * application that is given an id later, or a new one, starts with every slider
 * at full.
 *
 * ## What becomes of the role
 *
 * Where PipeWire is the server a sink in a group is sent without its
 * [SinkConfig.mediaRole]. Most versions of its session manager file a volume
 * under the role first, and a group turned down would turn down everybody's
 * music or notifications with it.
 */
public data class VolumeGroup(
    /**
     * What tells the group from the application's others, and what the system
     * files its volume under. Never shown to anybody. Kept the same from one run
     * to the next and from one release to the next, since a new one is a slider
     * that starts at full.
     */
    public val id: String,
    /**
     * What a person sees beside the application's name in the system's mixer,
     * in their language.
     *
     * On Linux [SinkConfig.mediaName] takes its place where one is given,
     * because the row has room for one line there and what is playing says more.
     */
    public val name: String,
) {
    init {
        require(id.isNotBlank()) { "id must not be blank" }
        require(name.isNotBlank()) { "name must not be blank" }
    }
}
