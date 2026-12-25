# Google Play: listing and form answers

The texts and answers for `com.saschah.opennodal` in the Play Console. Change them here first.

## Store listing

| Field | Text |
|---|---|
| App name | OpenNodal: 360° Photos |
| Short description | [short.txt](short.txt) |
| Full description | [full.txt](full.txt) |
| Category | App, Photography |
| Privacy policy | https://github.com/shaeberling/opennodal/blob/main/docs/PRIVACY.md |
| Website | https://github.com/shaeberling/opennodal |

The icon, the feature graphic and five phone screenshots (1080 × 1920) are in [graphics](graphics). They show
the simulated camera in Poly Haven's CC0 scenes; no real places from anyone's captures may be in them.

## App content

| Form | Answer |
|---|---|
| App access | All functionality is available without special access |
| Ads | No |
| Advertising ID | No |
| Data safety: does the app collect or share any of the required user data types? | No |
| Target age groups | 13–15, 16–17, 18 and over (under 13 brings in the Families policy) |
| Government app | No |
| Financial features | None |
| Health features | None |
| News app | No |

**Why "No" for data safety:** Google counts data as collected when the app sends it off the phone. This one
has no internet permission. What a user shares by tapping Share goes where they send it.

### Content rating

Category: a utility or other kind of app, not a game, social or communication app. Answer No to violence,
sexual content, language, drugs, gambling, buying digital goods, users interacting or exchanging content
within the app, sharing the user's location, and unrestricted internet access.

### Foreground service: data sync

Use case: **Local processing: Other**. It needs a link to a video that shows the user starting it.

What it does:

> When the user taps Done after a capture, the app stitches their photos into one 360° image on the phone.
> This takes from a few seconds to about a minute. A notification shows the progress, and the user can stop
> the stitch in the app. The service ends as soon as the image is finished.

If the task is deferred:

> The user is waiting for their 360° image, which opens as soon as it is stitched. Deferred, they would look
> at an empty screen after tapping Done.

If the task is interrupted:

> The stitch cannot be paused halfway. Interrupted, for example because the user switched to another app, it
> is lost and has to start again, and the user finds no image when they come back.

The video, 30 seconds or less: finish a capture, tap Done, go to the home screen, pull down the notification
with the progress, and return to the finished sphere.
