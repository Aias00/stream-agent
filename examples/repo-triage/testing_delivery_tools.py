"""Synthetic permission fixture; production never imports this module."""
class AllowedTools:
    def prepare(self,row,action,parameters):return 'synthetic-operation',{'operation_id':'synthetic-operation','status':'PREPARED'}
    def start(self,path):return None
    def receipt(self,path,review):return None
    def reconciled(self,*args):return None
