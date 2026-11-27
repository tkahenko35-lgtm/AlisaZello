package com.example.alisazello
import android.accessibilityservice.AccessibilityService
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
/** Best-effort UI automation for Yandex Music search results, enabled manually by user. */
class YandexMusicAccessibilityService : AccessibilityService() {
 override fun onAccessibilityEvent(event: AccessibilityEvent?) {
  if (event == null || event.packageName?.toString() != "ru.yandex.music") return
  val prefs=getSharedPreferences("alisa_music_accessibility", MODE_PRIVATE)
  val query=prefs.getString("pending_query",null) ?: return
  if (System.currentTimeMillis()-prefs.getLong("pending_since",0L)>45000L){prefs.edit().remove("pending_query").apply();return}
  val root=rootInActiveWindow ?: return
  val terms=query.lowercase().split(Regex("\\s+")).filter{it.length>1}; if(terms.isEmpty())return
  val nodes=mutableListOf<AccessibilityNodeInfo>(); collect(root,nodes)
  val match=nodes.firstOrNull{n-> val label=((n.text?.toString() ?: "")+" "+(n.contentDescription?.toString() ?: "")).lowercase();label.contains(query.lowercase())||terms.count{label.contains(it)}>=maxOf(1,terms.size-1)} ?: return
  var target:AccessibilityNodeInfo?=match
  repeat(6){if(target?.isClickable==true&&target?.isEnabled==true&&target!!.performAction(AccessibilityNodeInfo.ACTION_CLICK)){prefs.edit().remove("pending_query").apply();return};target=target?.parent}
  for(n in nodes){if(!n.isClickable||!n.isEnabled)continue;val label=((n.text?.toString() ?: "")+" "+(n.contentDescription?.toString() ?: "")).lowercase();if(terms.any{label.contains(it)}&&n.performAction(AccessibilityNodeInfo.ACTION_CLICK)){prefs.edit().remove("pending_query").apply();return}}
 }
 private fun collect(node:AccessibilityNodeInfo,out:MutableList<AccessibilityNodeInfo>){out.add(node);for(i in 0 until node.childCount)node.getChild(i)?.let{collect(it,out)}}
 override fun onInterrupt(){}
}