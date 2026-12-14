using System;
using System.IO;
using System.Text;
using System.Diagnostics;
using System.Windows.Forms;
using System.Drawing;
using Microsoft.Win32;
using System.Linq;
using System.Threading;
class Manyu : Form {
 static string root=AppDomain.CurrentDomain.BaseDirectory;
 static string folder=Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData),"ManyuVisionCheck");
 static string settings=Path.Combine(folder,"network82.txt");
 const string run="Software\\Microsoft\\Windows\\CurrentVersion\\Run",entry="ManyuGPT82";
 ComboBox cards=new ComboBox();
 Label state=new Label();
 TextBox key=new TextBox();
 CheckBox start=new CheckBox(),show=new CheckBox();
 NotifyIcon tray=new NotifyIcon();
 Process child;
 bool closing,auto,changing;
 string current="",preferred="",problem="";
 int wait=0;
 System.Windows.Forms.Timer timer=new System.Windows.Forms.Timer();
 static Process Info(string args){
  var p=new Process();
  p.StartInfo=new ProcessStartInfo("node.exe",args){WorkingDirectory=root,UseShellExecute=false,CreateNoWindow=true,RedirectStandardOutput=true,RedirectStandardError=true,StandardOutputEncoding=Encoding.UTF8};
  return p;
 }
 void TextAt(string t,int y){Controls.Add(new Label{Text=t,Left=24,Top=y,Width=480,Height=26});}
 void ButtonAt(string t,int x,int y,Action action){
  var b=new Button{Text=t,Left=x,Top=y,Width=108,Height=36};
  b.Click+=(s,e)=>action();Controls.Add(b);
 }
 void Status(string s){state.Text=s;tray.Text=("漫屿 V8.2 · "+s).Substring(0,Math.Min(60,("漫屿 V8.2 · "+s).Length));}
 void Reveal(){Show();WindowState=FormWindowState.Normal;Activate();}
 void Stop(){
  var p=child;child=null;key.Clear();show.Checked=false;cards.Enabled=true;
  if(p!=null){try{if(!p.HasExited){p.Kill();p.WaitForExit(2500);}}catch{}p.Dispose();}
  Status("已停止");
 }
 bool RefreshCards(){
  changing=true;
  try{
   using(var p=Info("cards.mjs")){
    p.Start();if(!p.WaitForExit(7000)){p.Kill();throw new Exception();}
    var list=p.StandardOutput.ReadToEnd().Split(new[]{'\r','\n'},StringSplitOptions.RemoveEmptyEntries);
    if(p.ExitCode!=0)throw new Exception();
    cards.Items.Clear();
    foreach(var line in list){
     var bits=line.Split(' ');
     cards.Items.Add(bits[0]+"  "+Encoding.UTF8.GetString(Convert.FromBase64String(bits[1])));
    }
   }
   cards.SelectedIndex=cards.Items.IndexOf(preferred);
   if(cards.SelectedIndex<0&&preferred==""&&cards.Items.Count>0)cards.SelectedIndex=0;
   if(cards.SelectedIndex<0){Status("等待已选网卡上线，或手动选择新地址");return false;}
   return true;
  }catch{Status("无法读取网卡，请检查 Node.js 和助手文件");return false;}
  finally{changing=false;}
 }
 void Launch(bool reset){
  if(child!=null||cards.SelectedIndex<0)return;
  current=cards.SelectedItem.ToString();problem="";
  var p=Info("session.mjs serve");
  p.StartInfo.EnvironmentVariables["MANYU_IP82"]=current.Split(' ')[0];
  p.StartInfo.EnvironmentVariables["MANYU_RESET82"]=reset?"1":"0";
  p.OutputDataReceived+=(s,e)=>{
   string line=e.Data;
   if(line==null||closing)return;
   try{BeginInvoke((Action)(()=>{
    if(p!=child)return;
    if(line.StartsWith("READY82 ")&&line.Length==28){
     key.Text=string.Join("-",Enumerable.Range(0,4).Select(i=>line.Substring(8+i*5,5)));
     preferred=current;
     try{File.WriteAllText(settings,current);Status("在线 · "+current+" · 最多 6 页并发");}
     catch{Status("在线 · 无法保存网卡选择");}
    }else if(line.Contains("先运行登录"))problem="请先运行 2-Login.cmd 登录";
    else if(line.Contains("\"busy\"")||line.Contains("\"stage\":\"lock\""))problem="请先关闭旧助手或其他助手窗口";
    else if(line.Contains("\"stage\":\"models\""))problem="检查网络、授权或模型可用性";
   }));}catch{}
  };
  try{
   p.Start();child=p;cards.Enabled=false;p.BeginOutputReadLine();p.BeginErrorReadLine();Status("正在连接并校验授权…");
  }catch{Stop();Status("启动失败，请检查 Node.js");}
 }
 void Tick(){
  if(child!=null && child.HasExited){
   Stop();Status(problem==""?"助手已退出，请检查网络和登录状态":problem);
   if(problem!="")auto=false;
   wait=6;
  }
  if(child==null&&auto&&wait--<=0){wait=3;if(RefreshCards())Launch(false);}
 }
 Manyu(bool hidden){
  Text="漫屿 GPT 电脑助手  V8.2";Font=new Font("Microsoft YaHei UI",10);
  ClientSize=new Size(510,350);MaximizeBox=false;FormBorderStyle=FormBorderStyle.FixedSingle;
  StartPosition=FormStartPosition.CenterScreen;
  Directory.CreateDirectory(folder);
  if(File.Exists(settings))preferred=File.ReadAllText(settings).Trim();
  TextAt("连接地址   ·   请选择可信局域网或 Tailscale",18);
  cards.SetBounds(24,47,340,32);cards.DropDownStyle=ComboBoxStyle.DropDownList;
  cards.SelectedIndexChanged+=(s,e)=>{if(!changing)auto=false;};Controls.Add(cards);
  ButtonAt("刷新网卡",378,43,()=>{if(child==null)RefreshCards();});
  state.SetBounds(24,89,468,33);Controls.Add(state);
  TextAt("固定配对码   ·   仅在自己的手机上输入",128);
  key.SetBounds(24,157,340,32);key.ReadOnly=true;key.UseSystemPasswordChar=true;Controls.Add(key);
  show.SetBounds(378,155,110,32);show.Text="显示";show.CheckedChanged+=(s,e)=>key.UseSystemPasswordChar=!show.Checked;Controls.Add(show);
  ButtonAt("启动",24,205,()=>{if(cards.SelectedIndex>=0){auto=true;Launch(false);}else RefreshCards();});
  ButtonAt("停止",142,205,()=>{auto=false;Stop();});
  ButtonAt("重置配对",260,205,()=>{
   if(cards.SelectedIndex<0)return;
   if(MessageBox.Show("将中断当前请求，所有旧手机需重新配对。确认重置？","漫屿",MessageBoxButtons.YesNo)!=DialogResult.Yes)return;
   auto=false;Stop();Launch(true);
  });
  ButtonAt("收起到托盘",378,205,()=>{show.Checked=false;Hide();});
  start.SetBounds(24,255,455,30);start.Text="登录 Windows 时自动启动并收起到托盘";
  using(var k=Registry.CurrentUser.OpenSubKey(run)){start.Checked=k!=null&&k.GetValue(entry)!=null;}
  start.Click+=(s,e)=>{
   try{
    if(start.Checked&&!File.Exists(settings))throw new Exception();
    using(var k=Registry.CurrentUser.CreateSubKey(run)){
     if(start.Checked)k.SetValue(entry,"\""+Application.ExecutablePath+"\" --tray");
     else k.DeleteValue(entry,false);
    }
   }catch{start.Checked=!start.Checked;MessageBox.Show("请先启动成功并确认有权保存启动项。");}
  };Controls.Add(start);
  TextAt("最小化或关闭窗口后继续运行。完全退出请右键托盘图标。",302);
  tray.Icon=SystemIcons.Application;tray.Visible=true;
  var menu=new ContextMenuStrip();
  menu.Items.Add("打开漫屿助手",null,(s,e)=>Reveal());
  menu.Items.Add("退出助手",null,(s,e)=>{closing=true;Close();});
  tray.ContextMenuStrip=menu;tray.DoubleClick+=(s,e)=>Reveal();
  Resize+=(s,e)=>{if(WindowState==FormWindowState.Minimized){show.Checked=false;Hide();}};
  FormClosing+=(s,e)=>{if(!closing&&e.CloseReason==CloseReason.UserClosing){e.Cancel=true;show.Checked=false;Hide();}};
  FormClosed+=(s,e)=>{closing=true;timer.Stop();Stop();tray.Dispose();};
  Shown+=(s,e)=>{
   if(hidden)Hide();
   auto=preferred!="";
   if(RefreshCards()){if(auto)Launch(false);else Status("选择地址后点击启动");}
   timer.Interval=5000;timer.Tick+=(o,v)=>Tick();timer.Start();
  };
 }
 [STAThread] static void Main(string[] args){
  bool first;
  using(var mutex=new Mutex(true,"Local\\ManyuGPTTray82",out first)){
   if(!first){MessageBox.Show("漫屿已在运行，请双击系统托盘中的助手图标。");return;}
   Application.EnableVisualStyles();
   Application.Run(new Manyu(args.Contains("--tray")));
  }
 }
}
