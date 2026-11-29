import json, os, subprocess, time, traceback
from pathlib import Path
from appium import webdriver
from appium.options.android import UiAutomator2Options
from appium.webdriver.common.appiumby import AppiumBy

OUT=Path("test-results"); OUT.mkdir(exist_ok=True)
report={"suite":"JARVIS 1.8.4 safe emulator test","checks":[],"screenshots":[],"errors":[]}
def check(name,status,detail=""): report["checks"].append({"name":name,"status":status,"detail":str(detail)[:2000]})
def shot(d,name):
 p=OUT/(name+".png"); d.save_screenshot(str(p)); report["screenshots"].append(str(p))
driver=None
try:
 opts=UiAutomator2Options()
 opts.platform_name="Android"; opts.automation_name="UiAutomator2"
 opts.device_name="Android Emulator"; opts.app=os.environ.get("APK_PATH","app-under-test.apk")
 opts.new_command_timeout=180; opts.auto_grant_permissions=False
 driver=webdriver.Remote("http://127.0.0.1:4723",options=opts)
 check("install_and_launch","PASS",driver.current_package)
 time.sleep(10); shot(driver,"01-launch")
 src=driver.page_source
 (OUT/"initial-ui.xml").write_text(src,encoding="utf-8")
 check("ui_hierarchy","PASS",src[:12000])
 check("screen_size","PASS",driver.get_window_size())
 edits=driver.find_elements(AppiumBy.CLASS_NAME,"android.widget.EditText")
 visible=[e for e in edits if e.is_displayed() and e.is_enabled()]
 check("visible_text_fields","PASS" if visible else "WARN",len(visible))
 if visible:
  target=visible[0]; target.click(); time.sleep(1)
  target.send_keys("JARVIS LAB TEST"); time.sleep(2); shot(driver,"02-text-entry")
  value=target.get_attribute("text") or ""
  check("text_entry","PASS" if "JARVIS LAB TEST" in value else "WARN",value)
 else:
  check("text_entry","WARN","No visible EditText on initial screen; no navigation or arbitrary buttons were tapped.")
 buttons=driver.find_elements(AppiumBy.XPATH,"//*[@clickable='true' and @enabled='true']")
 check("clickable_controls_inventory","PASS",len(buttons))
 (OUT/"final-ui.xml").write_text(driver.page_source,encoding="utf-8")
except Exception:
 check("emulator_test","FAIL",traceback.format_exc())
finally:
 try:
  p=subprocess.run(["adb","logcat","-d","-t","5000"],capture_output=True,text=True,timeout=30)
  (OUT/"logcat.txt").write_text(p.stdout[-1000000:],encoding="utf-8")
 except Exception as e: report["errors"].append("logcat: "+str(e))
 if driver:
  try: driver.quit()
  except Exception: pass
report["summary"]={"passed":sum(x["status"]=="PASS" for x in report["checks"]),"warnings":sum(x["status"]=="WARN" for x in report["checks"]),"failed":sum(x["status"]=="FAIL" for x in report["checks"])}
(OUT/"report.json").write_text(json.dumps(report,ensure_ascii=False,indent=2),encoding="utf-8")
print(json.dumps(report["summary"],ensure_ascii=False))
if report["summary"]["failed"]: raise SystemExit(1)
