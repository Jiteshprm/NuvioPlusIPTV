# Private test build notes

<!--
Private test notes: what's changed on dev since the last private test build (Build Private Test
App). Every change gets the same line here AND in TEST_NOTES.md. When the "What changed" box is
left empty, the private test build uses this list (headings with nothing under them are left out)
and then removes the lines it used, so the next one only shows what's new since. Typing in the box
uses the box instead and leaves this file alone.
-->

## Live TV
- Fixed: full screen from Sports could be black with the sound playing until another page was opened, on Amlogic boxes. Go back and forth between Sports with its small picture and full screen a few times, also on an interlaced channel such as PT| RTP 1.
- Changed: when the picture freezes after moving, or a channel comes in but shows nothing for 5 seconds (8 for 4K), it is started once from scratch, in a new window, then another copy of the channel is tried; it used to be restarted over and over, after which some boxes showed no channel at all. Channels that show one still picture should stay as they are.
- New: Settings, Live TV, Playback, "Stop when the TV is off", off at first, with how many minutes. Turn it on with 1 minute, play a channel and turn the TV off: the channel stops after about a minute, and the WebView page shows a sleeping TV with "TV is off, turn it on". It should not stop while something records or while the page is streaming, and nothing should start again by itself. Try it in full screen, in the guide's preview and in Multiview. The setting needs the TV to be known as off, see "Your TV" there.
- New: the WebView page says whether the TV is on or off, at the top. The device works it out from the HDMI connection, so it has to see the TV off and on once; until then it says that it is not known yet. Turn the TV off and on, wait ten seconds each time, and check the sign. Some TVs never show it.
- Fixed: a past show the provider refuses is given up on within seconds, with the provider's name and the error number, instead of being asked for in every way for a minute and then over and over. Try one on a channel whose catch-up is down, and check that others still play, also on a provider that needs an older kind of link.
- New: each recording has a log.txt in its folder: what kind of link it was made from, connections lost and made again, feed restarts and missing video with where, and how it ended. No logins or addresses. It should come along when a recording is moved to another drive.
- New: a recording says how much of the show the provider left out, for example "About 9 min missing: the provider didn't send it", in Recordings, in its menu and information, and on the WebView page. A few seconds are not mentioned. It only counts from recordings made with this version on.
- Fixed: a recording made while the provider's feed started over (often in an advert break) stopped playing properly there. Each restart is marked now, in live and catch-up recordings and in the pause buffer. Play across one, skip to just before and after it, and check the length.
- Fixed: on the WebView page, each playlist has its groups together under its name, in the same order as on the TV; a playlist could stop part way and carry on after another one. Channels with catch-up have the same clock icon as on the TV.
- New: the WebView page has Live TV and Recordings tabs. Recordings shows the same titles, episodes, times and progress as on the TV: play or resume on the TV (also with a channel or another recording on, and with the app on another page), stop, rename, delete, keep, mark as watched; change or cancel a scheduled one, or all of a repeating one; the options of a series; New recording. Check each on the TV as well. Playing a recording in the browser itself isn't there: play it on the TV and use Stream.
- New: on the WebView page the remote can be put away with Hide, and brought back with Remote at the edge. The picture and everything beside it get its room, the keyboard still works as the remote, and the browser remembers it.
- New: Settings, Live TV, WebView has an HTTP port and an HTTPS port; HTTPS was always on the port after the HTTP one. Change each, with HTTP, HTTPS and both on, and check that the page opens there. The same number for both, or one below 1024, is refused.
- Fixed: with HTTPS on, opening its port without https:// in front gave no answer at all. It should go to the https:// address by itself now.
- New: Settings, Live TV, WebView, HTTP or HTTPS: HTTP as before, HTTPS on the same port, or both, with HTTPS on the next port. With HTTPS the browser warns about the device's own certificate: go on anyway, or install it from the page under Open in another app and check the warning is gone, also after a restart of the device. Over HTTP, Chrome shouldn't complain about the VLC playlist file any more.
- New on the WebView page: channels with Dolby or MPEG layer 2 sound now have sound in browsers that can't play it (Chrome), converted on the device; those that can, like Safari, get it as it is. Player, beside Stream, chooses mpegts.js or the browser's own (HLS). Open in another app has links for VLC and others on a computer, Android and iPhone, and a wget command. Change channel with each of them playing. The TV's own sound should be as before.
- Fixed: on the WebView page, Stream stopped with Reconnecting in Chrome on broadcast channels (interlaced ones, and others joined in the middle), such as PT| RTP 1. Try one of those, change channel while streaming, and check an ordinary channel still streams.
- New: Settings, Live TV, WebView: a page for browsers on the network, off at first. Turn it on and open the address shown there: the picture of the TV with Refresh picture, Stream for the live video, the remote on the right, and the groups, channels and what's on now below. Press and hold keys, change channel from the list while streaming, and try it with another app on the TV. The provider should see no extra connection. Try another port and one address instead of all.
- New: separators in Favorites, headings with a picture and a text that say which channels come next. In Favorites, hold OK on a channel and choose Add separator above. It shows above that channel in the Channels tab, the guide and full screen's channel list; the highlight goes past it, and the number of favorites doesn't change. Move a channel up or down past one, change and remove one, and take the first channel under it out of Favorites: the separator should stay above the next.
- New: Settings, Live TV, Playback, "Channel List Stays For", 15 seconds as before unless changed. In full screen, press Left and then nothing: the channel list, a channel's shows and their details should stay that long, or until you close them. A button press starts the wait again.
- Menu on a group opens that group's options (it opened the last channel's), in the Guide and the Channels tab, also on a playlist heading. After moving the group and closing its options the highlight is still on it; after hiding it, on the group that took its place.
- Record a channel on each of two providers for a few minutes, then switch back and forth between them: each opens a few seconds behind live, not at the start of its recording. Also in Multiview, and with Live after rewinding. Playing the recording from Recordings still starts at its beginning.
- Go from Live TV to Recordings (or Settings) and back: the same channel should be highlighted. The same the other way round: Recordings opens on the tab and the item it was on. Check it with Back and with the side menu.
- Leaving full screen live TV always highlights the channel that is playing, also when it is in another category than the list was on, and with Show preview off. Check the Guide and the Channels tab.
- The Modern Guide keeps ongoing programme titles visible as you scroll and leaves more room for channel names.
- When changing channel order, the remote skips unavailable arrows and keeps the highlight on the moved row.
- Multiview checks streams once when you return. The remote skips unavailable buttons. Open Layout from the top bar and press Back to return to that button.


## Rewind Anytime

## Recordings
- New, off by default: Settings, Live TV, Recordings, "Record scheduled shows live". On, set a show to come to record on a channel with catch-up: it should start at its own time, not 10 minutes after it ends. One set before that changes over when you change it. Shows on now or over are still saved from catch-up.
- In a recording or a past show, skip with Left / Right and press OK: it settles on that spot and the bar stays closed, so Left / Right go on skipping, as often as you like. A second OK opens the bar. Try it with a recording that's still running too.
- In Recordings, delete one from its card: the highlight leaves Delete and goes to the next recording in the list, where OK plays it. Try the last in the list, an episode of a show, and Delete All on a show.
- When a catch-up download finishes and its recording plays, Back goes to Recordings, with that recording highlighted, not to Live TV.
- In full screen, the channel's details card has only Watch now and, when there are any, Backups. In its list of shows, one on now has the same two, on its card and on holding OK. A past one has Play, Record, Play between and Record between (only on channels with catch-up), and one still to come has Record. The times screens name the channel on their first line, only to read: it has no arrows and the highlight doesn't stop on it.
- Record a past show from a provider that sends catch-up in minute-long pieces, then skip around in it from Recordings: it should pick up again within a few seconds each time, and the folder should end up with one .ts file. In one saved before this, skipping can take up to a minute, with the loading ring, but it shouldn't stop with an error.
- Settings, Live TV, Recordings has Recording has priority under Limit connections per provider, only available while that is on. On a provider with one connection, watch a channel and let a scheduled recording of another one start: with it on, this TV switches to the channel being recorded; with it off, the recording fails and says why. A show saved from catch-up shows how far it is instead, then plays.
- In full screen, press Left, Right to the details card, Down to the channel's shows, then Right twice from a show: its card has Play, Record, Play between and Record between, one under the other. Play between and Record between ask for a start and an end in the past; playing stops at that end and goes back to live. Record, here and everywhere else in Live TV, now asks for the times first, starting from the listing's own: try a past show with the end 10 minutes later, a show on now, and one still to come, which opens Schedule a Recording.
- In Recordings, press Live on a running recording of an HD or FHD channel: it should show the picture, not a black screen with sound. The same when you open a channel that is being recorded straight to full screen from the channel list.
- In full screen, press Left, Right to the details card, Down to the channel's shows, then OK on a past one: it now asks Watch from the start or Record. With Limit connections per provider on and the provider's last connection used by what you're watching, Record stops it, shows the download in the middle of the screen and plays the recording when it's saved. Try Continue in the background and Cancel Recording (what was playing comes back). With a connection free, it saves in the background and playback carries on.
- In Recordings, a recording that's running has Live between Watch and Stop: it opens its channel live, full screen, while the recording carries on. Back returns to that recording. Watch still plays the recording from its start or where you left off. Try it with two recordings on different providers.
- Settings, Live TV, Recordings has Active recordings shown under Limit connections per provider (2 unless changed). With three or more recording, try 1, 3 and All: Recordings lists that many at the top, one below the other, and a line counts the rest. Up, Down, Watch and Stop should work on each, and Back from watching one should return to it.
- In Recordings, Scheduled, OK on a recording now has Change Recording at the top. It opens the same screen as Schedule a Recording, on that recording's own name and times. Try a later start, another length and another name, and check that it records then. One that repeats can be changed on its own or all together. The guide should still show the show as set to record.
- While a channel is being recorded, the player's More menu has Change recording stop time under Active Recording, between the buttons and Play bar. It opens the same choices as starting a recording; try a later time, an earlier one and Until I stop it, and check that the recording ends then.
- After playing a recording, Back goes straight to Recordings, without showing Live TV first, with the last played one highlighted. Check it with Recordings opened from Live TV and from the side menu, and after going on to the next episode.
- With "Limit connections per provider" on, record a channel on a provider with one connection, record another on a second provider, then go back to the first. It should play again a few seconds behind live, with no message, and both recordings should carry on. Another channel of either provider should still be refused. Also open a channel being recorded in a Multiview pane, then take it full screen and back.
- Recordings now always shows the date: "Today 23 Dec", "Tomorrow 24 Dec", "Yesterday 22 Dec", else "Sun 29 Nov". Check a recording from yesterday and one from last weekend in Recorded, and today's and tomorrow's in Scheduled.
- A red recording mark shows beside a channel in the channel list, the guide and full screen's channel list while it is being recorded. Start a recording and check that it appears after a few seconds, and that it goes when the recording stops.
- After playing a recording, Back returns the highlight to that recording instead of the top of the list. Try one far down the list, an episode inside a show, one played from a show's own page and one played with Play next.
- New recording schedules are saved before they are activated. Check that a scheduled recording survives an app restart and that a failed save shows a warning.

## Sports
- In Modern All Events, press Down from Today to reach the games and Back from a game row to open the side menu.
- A manual channel search takes priority over an automatic scan for the same game.
- Open team selection or rearrange sports from Settings. Press Back and check that the highlight returns to the setting you opened.
- Sports skips add-on notices that say no streams are available and keeps looking for playable feeds.
- On a Modern game page, both scores fit beside the preview. Try a channel near the bottom of the list. The highlight should stay there while it plays.
- After unfollowing a team, check that you can keep moving through the list.
- My Sports: "Live and today" now shows only games that are live or start today, and is hidden when there are none. The row under it is now "Upcoming" and starts with the next days, so a game no longer shows in both rows. Please check both rows on a day with games and on a day without.

## Other
- With both Nuvio + IPTV and this test app installed, the home screen of LineageOS TV boxes lists both apps (it left the test app out). The test app's icon color goes back to Original once.
- Search reuses matching catalog requests. Press Done and check that the highlight moves to results for the latest search.
- Check D-pad navigation in the Guide, Search and player when the previous selection is unavailable.
- Home updates IPTV Continue Watching without reloading other rows. Switch episodes, return to Home and check that the latest episode resumes. Scroll through a long movie row and check that your place is kept as progress changes.
- NuTube and Music can now refresh a stream once if its link has expired before playback starts or a gateway error interrupts playback. Check that playback resumes at the same position.
- A failed manual Trakt library refresh now shows an error and keeps cached items.
- Profile edits now distinguish between a failed save and a successful local save with a cloud sync error.
- Music keeps previously loaded library sections when a refresh fails. Check pause and resume while a song is buffering.
- Add the same song twice, shuffle, remove one copy and turn shuffle off. Check that the other copy stays in the queue. Closing Now Playing should also stop a pending album or artist page from opening.
- NuTube ignores late details from the previous video. If every download exceeds your saved quality limit, choose a size manually.
- In NuTube, use Retry if the next page fails to load. Check that the videos you already loaded stay in place.
- Check Library focus after sorting and filtering. In Discover, you can retry a failed page without starting over.
- Switch episodes while details are loading. The previous episode’s details should no longer appear.
- NuTube playback errors now include more technical details in the report without including video links.
- If copying settings fails, your choices stay on screen so you can retry.
- Updated to Nuvio 1.2.0-beta.9: smoother movie and show pages, opening straight on the right episode from the Calendar and after the player, better automatic subtitle sync, right-to-left fixes, and MDBList and Home fixes. Please check Home, movie and show pages, the side menu, subtitles and Continue Watching.
- Updates: everyone now starts on Stable. Frequent test builds are only for people who pick Beta in Settings › About › Update channel and confirm the warning, and switching back offers the last Stable version when it fits.
