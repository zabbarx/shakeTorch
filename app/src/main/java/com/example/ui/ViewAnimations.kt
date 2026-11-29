package com.example.ui

import android.annotation.SuppressLint
import android.view.MotionEvent
import android.view.View
import android.view.animation.DecelerateInterpolator
import android.widget.ImageView

object ViewAnimations {

  private val decelerate = DecelerateInterpolator()

  @SuppressLint("ClickableViewAccessibility")
  fun attachPressFeedback(view: View, pressedScale: Float = 0.96f) {
    view.setOnTouchListener { v, event ->
      when (event.actionMasked) {
        MotionEvent.ACTION_DOWN -> {
          v.animate()
            .scaleX(pressedScale)
            .scaleY(pressedScale)
            .setDuration(90L)
            .setInterpolator(decelerate)
            .start()
        }
        MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
          v.animate()
            .scaleX(1f)
            .scaleY(1f)
            .setDuration(140L)
            .setInterpolator(decelerate)
            .start()
        }
      }
      false
    }
  }

  fun setExpanded(container: View, chevron: ImageView, expanded: Boolean, animate: Boolean = true) {
    val targetRot = if (expanded) 180f else 0f
    if (!animate) {
      container.visibility = if (expanded) View.VISIBLE else View.GONE
      container.alpha = if (expanded) 1f else 0f
      chevron.rotation = targetRot
      return
    }

    chevron.animate()
      .rotation(targetRot)
      .setDuration(180L)
      .setInterpolator(decelerate)
      .start()

    if (expanded) {
      container.alpha = 0f
      container.visibility = View.VISIBLE
      container.animate()
        .alpha(1f)
        .setDuration(180L)
        .setInterpolator(decelerate)
        .withEndAction(null)
        .start()
    } else {
      container.animate()
        .alpha(0f)
        .setDuration(130L)
        .setInterpolator(decelerate)
        .withEndAction { container.visibility = View.GONE }
        .start()
    }
  }

  fun pulseBadge(view: View) {
    view.animate()
      .scaleX(1.07f)
      .scaleY(1.07f)
      .setDuration(120L)
      .setInterpolator(decelerate)
      .withEndAction {
        view.animate()
          .scaleX(1f)
          .scaleY(1f)
          .setDuration(160L)
          .setInterpolator(decelerate)
          .start()
      }
      .start()
  }
}
