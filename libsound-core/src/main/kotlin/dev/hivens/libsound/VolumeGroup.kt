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
 * How well a group is remembered from one run to the next is up to the system,
 * and some start it at full. So an application keeps the volume and the mute
 * itself as well.
 *
 * An application that sets the volume and the mute it has stored before the
 * first [AudioSink.open] starts at the right ones everywhere.
 *
 * ## What the system is told
 *
 * A stream in a group may go to the server under an id that is not the
 * application's and without its [SinkConfig.mediaRole]. What follows is how it
 * is today, and nothing to build on.
 *
 * WirePlumber files a volume under the application's id and offers no other key,
 * so on Linux the id is [SinkConfig.applicationId], a slash and the [id] of the
 * group. That matches no `.desktop` entry, and a panel that sorts streams by it
 * shows the application once for each group. The name and the icon stay the
 * application's.
 *
 * The role is left out because a server acts on it for everybody. Most versions
 * of WirePlumber file a volume under the role first, and a group turned down
 * would turn down everybody's music or notifications with it. PulseAudio mutes
 * music and video while a call lasts, and that would pass for a mute somebody
 * chose for the group. The mixers of this library are told it all the same, so
 * [AudioStream.mediaRole] has it on Linux and [VolumeMixer.hush] finds it.
 *
 * A sink in no group keeps its role. That is why its mute stays in its own
 * samples on Linux and never reaches the mixer, see [AudioSink.setMuted]: one
 * that a person is to see there needs a group.
 *
 * ## What has to stay the same
 *
 * People's volumes are filed under the application's id and the group's, so both
 * are for good. Without an [SinkConfig.applicationId] the name stands in for it,
 * and an application that is given an id later, or a new one, starts with every
 * slider at full.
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
