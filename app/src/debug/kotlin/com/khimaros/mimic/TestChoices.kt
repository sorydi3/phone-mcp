package com.khimaros.mimic

import android.app.Activity

// debug builds only: two activities for one action, neither of them a default. an intent
// with that action alone always makes android show its chooser, on any device.
class TestChoiceA : Activity()

class TestChoiceB : Activity()
