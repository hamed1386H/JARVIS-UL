import json, os, re, subprocess, time, traceback
from pathlib import Path
from appium import webdriver
from appium.options.android import UiAutomator2Options
from appium.webdriver.common.appiumby import AppiumBy

OUT=Path("test-results"); OUT.mkdir(exist_ok=True)
report={"suite":"JARVIS HUMAN TESTER 0.1","started_at":time.strftime("%Y-%m-%dT%H:%M:%SZ",time.gmtime()),"checks":[],"screenshots":[],"errors":[]}
def check(name,status,detail=""):
    report["checks"].append({"name":name,"status":status,"detail":str(detail)[:1500]})
def shot(driver,name):
    p=OUT/(name+".png"); driver.save_screenshot(str(p)); report["screenshots"].append(str(p))
def adb_log():
    try:
        p=subprocess.run(["adb","logcat","-d","-t","5000"],capture_output=True,text=True,timeout=30)
        (OUT/"logcat.txt").write_text(p.stdout[-1_000_000:],encoding="utf-8")
    except Exception as e: report["errors"].append("logcat: "+str(e))
driver=None
try:
    opts=UiAutomator2Options()
    opts.platform_name="Android"; opts.automation_name="UiAutomator2"
    opts.device_name="Android Emulator"; opts.app=os.environ.get("APK_PATH","app-under-test.apk")
    opts.new_command_timeout=180; opts.auto_grant_permissions=False
    driver=webdriver.Remote("http://127.0.0.1:4723",options=opts)
    check("install_and_launch","PASS",driver.current_package)
    time.sleep(8); shot(driver,"01-launch")
    check("initial_screen_source","PASS",driver.page_source[:12000])
    # Capture current view and safely try a bounded number of clickable controls.
    try:
        nodes=driver.find_elements(AppiumBy.XPATH,"//*[@clickable='true' and @enabled='true']")
        check("clickable_controls_found","PASS",len(nodes))
        for i in range(min(len(nodes),10)):
            try:
                fresh=driver.find_elements(AppiumBy.XPATH,"//*[@clickable='true' and @enabled='true']")
                if i>=len(fresh): break
                node=fresh[i]; label=(node.get_attribute("text") or node.get_attribute("content-desc") or node.get_attribute("resource-id") or "control")
                if not node.is_displayed(): continue
                node.click(); time.sleep(1.2); shot(driver,f"tap-{i+1}")
                check(f"tap_control_{i+1}","PASS",label)
            except Exception as e: check(f"tap_control_{i+1}","WARN",e)
    except Exception as e: check("clickable_controls_found","WARN",e)
    # Text-entry smoke test: focus first visible EditText and type a harmless marker.
    try:
        edits=driver.find_elements(AppiumBy.CLASS_NAME,"android.widget.EditText")
        if edits:
            target=next((x for x in edits if x.is_displayed() and x.is_enabled()),None)
            if target:
                target.click(); time.sleep(1)
                target.send_keys("JARVIS LAB TEST")
                time.sleep(1); shot(driver,"text-entry")
                value=target.get_attribute("text") or ""
                check("text_entry","PASS" if "JARVIS LAB TEST" in value else "WARN",value)
            else: check("text_entry","WARN","No visible enabled EditText")
        else: check("text_entry","WARN","No EditText found on current screen")
    except Exception as e: check("text_entry","FAIL",e)
    try: (OUT/"final-ui.xml").write_text(driver.page_source,encoding="utf-8")
    except Exception as e: report["errors"].append("page_source: "+str(e))
except Exception as e:
    check("install_and_launch","FAIL",traceback.format_exc())
finally:
    adb_log()
    if driver:
        try: driver.quit()
        except Exception: pass
report["finished_at"]=time.strftime("%Y-%m-%dT%H:%M:%SZ",time.gmtime())
report["summary"]={"passed":sum(x["status"]=="PASS" for x in report["checks"]),"warnings":sum(x["status"]=="WARN" for x in report["checks"]),"failed":sum(x["status"]=="FAIL" for x in report["checks"])}
(OUT/"report.json").write_text(json.dumps(report,ensure_ascii=False,indent=2),encoding="utf-8")
print(json.dumps(report["summary"],ensure_ascii=False))
if report["summary"]["failed"]: raise SystemExit(1)
