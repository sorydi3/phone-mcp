package com.khimaros.mimic

import android.app.Activity

// debug builds only: two activities for one action, neither of them a default. an intent
// with that action alone always makes android show its chooser, on any device.
class TestChoiceA : Activity()

class TestChoiceB : Activity()

// debug builds only: an activity of CATEGORY_INFO beside the launcher entry, MainActivity.
// android's getLaunchIntentForPackage prefers it, and a launch by package may not.
class TestInfo : Activity()
