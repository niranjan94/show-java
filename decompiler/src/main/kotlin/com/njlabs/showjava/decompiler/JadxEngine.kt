package com.njlabs.showjava.decompiler

import android.os.Build

object JadxEngine : DecompilerEngine by JadxAdapter(Build.VERSION.SDK_INT)
