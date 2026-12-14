# [RELEASE] Orbit B-hyve

As posted on the Hubitat Community, 13 December 2026:
https://community.hubitat.com/t/release-orbit-b-hyve/168100

---

Hi all,

I've just put together an independent integration for Orbit b-hyve irrigation timers using its undocumented cloud API.

I'm aware of the previous Orbit Bhyve and Bhyve+ integrations. Having read through the earlier support threads, there appear to have been some issues with multiple timers and valve control. I'd be particularly interested in feedback from anyone who has experienced those problems.

You get one Hubitat device per zone, with Valve and Switch capabilities, a `runFor(minutes)` command, and battery, signal and online state as attributes.

Updates come over a WebSocket, so anything you start in the b-hyve app shows up in Hubitat straight away. It's cloud based, which isn't ideal.

I've tested it with two HT-34 hose timers connected to a single BH-1 Gen 2 hub, running multiple zones successfully. It works well on my setup, but other hardware configurations remain untested.

Your existing b-hyve schedules are left alone and keep running, so this doesn't take over your watering.

https://github.com/GordonThelander/hubitat-bhyve

Have a look, kick the tyres, and let me know if anything breaks.

Cheers,
Gordon
