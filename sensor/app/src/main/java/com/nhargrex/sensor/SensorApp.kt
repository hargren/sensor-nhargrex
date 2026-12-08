package com.nhargrex.sensor

import android.app.Application

/** The app's Application class (named in the manifest). Sensor history now comes from Firestore
 *  (the Pi's hourly summaries), so there is no local database any more. */
class SensorApp : Application()
